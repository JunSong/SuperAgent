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
- **Default managed CLIs:** CLIs with a passed real-binary managed round-trip (`deepseek`, `claude`, `kimi`).

## Default managed CLIs

| CLI | Protocol | Cred unit | Real binary E2E | Status |
| --- | --- | --- | --- | --- |
| deepseek | anthropic | env + patch | `dsh` gated E2E: bash tool_call + `status:completed`, ≥2 upstream, shadow, revoke | **通过 → 默认开启** |
| claude | anthropic | env + settings unit | `claude` gated E2E: print/stream-json through gateway, company key on vendor only | **通过 → 默认开启** |
| kimi | openai chat | config unit | `kimi` gated E2E: config.toml token + chat completions through gateway | **通过 → 默认开启** |
| glm | anthropic | via Claude runner + `CLAUDE_CONFIG_DIR` unit | same binary as claude; dedicated glm E2E not yet added | 未验证 — 不进默认 |
| codex | openai Responses | env subprocess unit + HTTP Responses IT | **协议缺口**：Codex 0.17+ 用 WebSocket 连 `/responses`；网关仅允许 POST（实测 `ForbiddenException: 受管网关仅允许 POST`）。有凭据注入用例（`codexManagedCredentialLaunchKeepsCompanyKeyOutOfProcess`），**不是** round-trip。 | **暂不支持受管 — 不进默认** |
| qwen | openai | env unit | no dedicated real-binary gateway E2E yet | 未验证 — 不进默认 |
| grok | openai | env unit (+ legacy host-key regression) | no gateway round-trip with real `grok agent` yet | 未验证 — 不进默认 |

Deploy default: `managed-clis: ${SUPERAGENT_GATEWAY_MANAGED_CLIS:deepseek,claude,kimi}`.

Company override / empty list rollback covered by `GatewayCompanyRollbackTest` / `GatewaySettingsControllerTest` / `GatewaySettingsSecurityTest`.

Real-binary E2E is **gated**: set `SUPERAGENT_GATEWAY_CLI_E2E=1`. When the gate is on and a required binary is missing, the test fails (does not silently skip). Always-on HTTP ITs in the same class cover OpenAI Responses forward + Anthropic 401 reject without needing CLIs.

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
