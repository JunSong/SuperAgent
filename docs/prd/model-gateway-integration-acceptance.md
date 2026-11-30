# Model gateway · integration acceptance

| Field | Value |
| --- | --- |
| Branch | `feat/model-gateway` |
| Baseline | `0216b9c` + local review fixes (uncommitted) |
| Scope | Gateway core + shadow metering (no employee quota ledger) |

## In this PR

- Per-run opaque tokens; CLI gets gateway URL + token; company keys stay on the control plane.
- Pass-through Anthropic Messages / OpenAI Chat Completions / OpenAI Responses.
- `ModelRunLeaseService` + `ModelRunGrantAccess`; configurable `self-url`.
- Shadow usage excluded from monthly quota / summary / ordinary CSV.
- Failover on 401/403/429 before CLI sees headers; hung error bodies are cancelled (not drained to EOF).
- **Admin rollback:** `GET/PUT /api/v1/settings/gateway` (ADMIN write via `/api/v1/settings/**`). Partial update: omitted/`null` `managedClis` does not materialize inheritance; `[]` turns gateway off for that company; never-saved companies inherit deploy default.

## Default managed CLIs

Process default remains **empty** until each CLI passes a managed round-trip with a real binary. Enable with `SUPERAGENT_GATEWAY_MANAGED_CLIS` or `PUT /api/v1/settings/gateway`. Eligible: `deepseek,claude,glm,codex,kimi,qwen,grok`.

| CLI | Protocol | Cred / unit | Gateway stub | Real CLI binary | Status |
| --- | --- | --- | --- | --- | --- |
| deepseek | anthropic | env unit | proxy + failover/shadow | not run here | 待验 — 缺本机二进制联调 |
| claude | anthropic | env + settings unit | shared proxy | not run here | 待验 |
| glm | anthropic | via claude runner | — | not run here | 待验 |
| codex | openai | env subprocess unit | — | not run here | 待验 |
| kimi | openai | config unit | — | not run here | 待验 |
| qwen | openai | env unit | — | not run here | 待验 |
| grok | openai | — | — | not run here | 待验 |

**Scope note for maintainers:** shipping with empty default (infra on, gateway off until enabled) matches “only verified CLIs in the default list.” Confirm if that is acceptable vs forcing a non-empty default after live E2E.

Company rollback verified: shared tenant store + `GatewayCompanyRollbackTest` / `GatewaySettingsControllerTest` (admin entry `PUT /api/v1/settings/gateway`).

## How to verify

```bash
mvn -T 1C -pl superagent-gateway,superagent-runtime,superagent-cost,superagent-platform,superagent-web -am test \
  -Dtest=ManagedCliNoRealKeyTest,QuotaServiceTest#gatewayShadowRowsDoNotConsumeMonthlyQuota,TokenUsageServiceTest#shadow*,UpstreamProxyFailoverTest,ModelRunGrantAccessTest,UpstreamProxyShadowUsageTest,UpstreamProxyReviewFixesTest,ModelRunGrantsTest,GatewayPolicyServiceTest,GatewayCompanyRollbackTest,GatewaySettingsControllerTest,GatewaySettingsSecurityTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```
