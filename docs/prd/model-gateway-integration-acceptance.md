# Model gateway · integration acceptance

| Field | Value |
| --- | --- |
| Branch | `feat/model-gateway` |
| Baseline | `fcef113` + local acceptance work (uncommitted until confirmed) |
| Scope | Gateway core + shadow metering (no employee quota ledger) |

## In this PR

- Per-run opaque tokens; CLI gets gateway URL + token; company keys stay on the control plane.
- Pass-through Anthropic Messages / OpenAI Chat Completions / OpenAI Responses (**HTTP POST only**).
- `ModelRunLeaseService` + `ModelRunGrantAccess`; configurable `self-url`.
- Shadow usage excluded from monthly quota / summary / ordinary CSV.
- Failover on 401/403/429 before CLI sees headers; hung error bodies are cancelled (not drained to EOF).
- **Admin rollback:** `GET/PUT /api/v1/settings/gateway` (ADMIN). Partial update: omitted/`null` does not materialize inheritance; `[]` turns gateway off for that company.
- **Default managed CLIs:** empty (opt-in). Eligible allow-list is only CLIs with a passed real-binary managed round-trip (`deepseek`, `claude`, `kimi`).

## Managed CLI allow-list (eligible) vs deploy default

| CLI | Protocol | Cred unit | Real binary E2E | Eligible | Deploy default |
| --- | --- | --- | --- | --- | --- |
| deepseek | anthropic | env + patch | `dsh` gated E2E: bash tool_call + `status:completed`, ≥2 upstream, shadow, revoke | **yes** | off (admin enables) |
| claude | anthropic | env + settings unit | `claude` gated E2E with non-blank grant model + helper-model pin; company key on vendor only | **yes** | off (admin enables) |
| kimi | openai chat | config unit | `kimi` gated E2E: config.toml token + chat completions through gateway | **yes** | off (admin enables) |
| glm | anthropic | via Claude runner + `CLAUDE_CONFIG_DIR` unit | same binary as claude; dedicated glm E2E not yet added | no | — |
| codex | openai Responses | env subprocess unit + HTTP Responses IT | **协议缺口**：Codex 0.17+ 用 WebSocket 连 `/responses`；网关仅允许 POST。 | no | — |
| qwen | openai | env unit | no dedicated real-binary gateway E2E yet | no | — |
| grok | openai | env unit (+ legacy host-key regression) | no gateway round-trip with real `grok agent` yet | no | — |

Deploy default: `managed-clis: ${SUPERAGENT_GATEWAY_MANAGED_CLIS:}` (empty). **Upgrade note:** after this change the gateway does not manage any CLI until an admin opts in via `PUT /api/v1/settings/gateway` (or `SUPERAGENT_GATEWAY_MANAGED_CLIS`). Host CLI login keeps working. A managed CLI requires a company API Key — it cannot use host CLI login.

Company override / empty list rollback covered by `GatewayCompanyRollbackTest` / `GatewaySettingsControllerTest` / `GatewaySettingsSecurityTest`.

Real-binary E2E is **gated**: set `SUPERAGENT_GATEWAY_CLI_E2E=1`. When the gate is on and a required binary is missing, the test fails (does not silently skip). Always-on HTTP ITs cover OpenAI Responses forward, Anthropic 401 reject, and Anthropic helper-Haiku allow / cross-vendor deny — no real CLI required.

## How to verify

```bash
# Always-on unit / IT (CI-safe)
mvn -T 1C -pl superagent-gateway,superagent-runtime,superagent-cost,superagent-platform,superagent-web -am test \
  -Dtest=ManagedCliNoRealKeyTest,ManagedCliBinaryGatewayE2ETest,QuotaServiceTest#gatewayShadowRowsDoNotConsumeMonthlyQuota,TokenUsageServiceTest#shadow*,UpstreamProxyFailoverTest,ModelRunGrantAccessTest,UpstreamProxyShadowUsageTest,UpstreamProxyReviewFixesTest,ModelRunGrantsTest,GatewayPolicyServiceTest,GatewayCompanyRollbackTest,GatewaySettingsControllerTest,GatewaySettingsSecurityTest \
  -Dsurefire.failIfNoSpecifiedTests=false

# Optional real-binary E2E (requires project runtime CLIs under superagent-server/data/runtime/node/current/bin)
SUPERAGENT_GATEWAY_CLI_E2E=1 mvn -T 1C -pl superagent-gateway -am test \
  -Dtest=ManagedCliBinaryGatewayE2ETest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

Evidence logs (not committed): `superagent-gateway/target/gateway-e2e-*.log`.
