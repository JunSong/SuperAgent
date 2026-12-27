package com.superagent.platform.provider;

import com.superagent.api.provider.ProviderDto;
import com.superagent.api.provider.ProviderModelDto;
import com.superagent.core.provider.ModelProvider;
import com.superagent.core.provider.ModelProviderStore;
import com.superagent.core.provider.ProviderCatalog;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.chat.RunCredential;
import com.superagent.runtime.cli.CliPaths;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderServiceTest {

    @Test
    void scheduledCheckWithoutCredentialDoesNotSelectAKeyOrCallTheModel() {
        InMemoryStore store = new InMemoryStore();
        CredentialService credentials = org.mockito.Mockito.mock(CredentialService.class);
        FakeInference inference = new FakeInference();
        ProviderService service = new ProviderService(store, new FakeProbe(true, true), new FakeFetcher(), inference, credentials);
        ModelProvider provider = new ModelProvider("no-key", "codex", true, true, true, "1.2.3", null,
                "ok", null, null, null, null, null, java.time.Instant.now(), java.time.Instant.now());
        assertThat(service.refreshInference(provider)).isTrue();
        assertThat(inference.calls).isZero();
        org.mockito.Mockito.verify(credentials, org.mockito.Mockito.never()).current("codex");
    }

    @Test
    void theSweepChecksAWorkingModelDailyAndBacksOffAFailingOne() {
        java.time.Instant t = java.time.Instant.parse("2026-11-27T00:00:00Z");
        ProviderModelDto fresh = new ProviderModelDto("m", "m", List.of(), null, "none", null, true);
        assertThat(ProviderService.dueForSweep(fresh, t)).isTrue();               // never checked: at once

        ProviderModelDto ok = fresh.checked(true, null, t);
        assertThat(ProviderService.dueForSweep(ok, t.plus(java.time.Duration.ofHours(12)))).isFalse();
        assertThat(ProviderService.dueForSweep(ok, t.plus(java.time.Duration.ofHours(24)))).isTrue();

        ProviderModelDto failed = fresh.checked(false, "boom", t);                  // 1st failure: an hour
        assertThat(ProviderService.dueForSweep(failed, t.plus(java.time.Duration.ofHours(1)))).isTrue();
        ProviderModelDto thrice = failed.checked(false, "boom", t).checked(false, "boom", t);   // 3rd: four hours
        assertThat(thrice.inferFailures()).isEqualTo(3);
        assertThat(ProviderService.dueForSweep(thrice, t.plus(java.time.Duration.ofHours(2)))).isFalse();
        assertThat(ProviderService.dueForSweep(thrice, t.plus(java.time.Duration.ofHours(4)))).isTrue();
        ProviderModelDto many = fresh;
        for (int i = 0; i < 20; i++) {
            many = many.checked(false, "boom", t);
        }
        assertThat(ProviderService.dueForSweep(many, t.plus(java.time.Duration.ofHours(24)))).isTrue();   // capped at a day

        // Checked by running the CLI itself (some 20K tokens each): a working model weekly, a failing one up to that.
        java.time.Duration week = ProviderService.CLI_HEALTHY_RECHECK;
        assertThat(ProviderService.dueForSweep(ok, t.plus(java.time.Duration.ofDays(3)), week)).isFalse();
        assertThat(ProviderService.dueForSweep(ok, t.plus(java.time.Duration.ofDays(7)), week)).isTrue();
        assertThat(ProviderService.dueForSweep(many, t.plus(java.time.Duration.ofDays(2)), week)).isFalse();
        assertThat(ProviderInferenceProbe.checksThroughCli("codex", null)).isTrue();   // a subscription login
        assertThat(ProviderInferenceProbe.checksThroughCli("codex",
                new com.superagent.core.chat.RunCredential("c", null, "sk", true))).isFalse();
        assertThat(ProviderInferenceProbe.checksThroughCli("gemini",
                new com.superagent.core.chat.RunCredential("c", null, "sk", false))).isFalse();

        assertThat(thrice.checked(true, null, t).inferFailures()).isZero();       // one success clears the count
    }

    @org.junit.jupiter.api.BeforeEach
    void inCompany() {
        com.superagent.core.tenant.TenantContext.set("acme"); // work handed to other threads carries the company
    }

    @org.junit.jupiter.api.AfterEach
    void leaveCompany() {
        com.superagent.core.tenant.TenantContext.clear();
    }

    private static final class InMemoryStore implements ModelProviderStore {
        private final Map<String, ModelProvider> rows = new LinkedHashMap<>();
        @Override public List<ModelProvider> list() { return new ArrayList<>(rows.values()); }
        @Override public Optional<ModelProvider> findById(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public Optional<ModelProvider> findByKey(String key) {
            return rows.values().stream().filter(p -> p.providerKey().equals(key)).findFirst();
        }
        @Override public ModelProvider save(ModelProvider p) { rows.put(p.id(), p); return p; }
        @Override public void delete(String id) { rows.remove(id); }
    }

    /** Probe double: pretends the CLI is installed at a fixed version, with configurable auth. */
    private static final class FakeProbe extends ProviderProbe {
        private final boolean installed;
        private final boolean authed;
        boolean claudeAuthed;
        boolean unreachable; // no machine to run a check on (the Workers still connecting after a start)
        FakeProbe(boolean installed, boolean authed) {
            super(new CliPaths(System.getProperty("java.io.tmpdir") + "/sa-test-node"));
            this.installed = installed;
            this.authed = authed;
        }
        @Override public Optional<Path> findBinary(String cli) {
            return installed ? Optional.of(Path.of("/bin/" + cli)) : Optional.empty();
        }
        @Override public Optional<String> version(Path binary, List<String> args) { return Optional.of("1.2.3"); }
        @Override public boolean looksAuthenticated(ProviderCatalog.Entry e) { return authed; }
        @Override public boolean codexLoggedIn() { return authed; }
        @Override public boolean claudeLoggedIn() throws ProbeUnreachableException {
            if (unreachable) {
                throw new ProbeUnreachableException("no Worker connected");
            }
            return claudeAuthed;
        }
    }

    /** Fetcher double: returns a fixed list, or fails when {@code error} is set. */
    private static final class FakeFetcher extends ProviderModelFetcher {
        List<ProviderModelDto> models = List.of(
                new ProviderModelDto("gpt-6-sol", "GPT-6 Sol", List.of("low", "medium", "high"), "medium", "model", 400000, true));
        String error;
        RunCredential lastCredential;
        FakeFetcher() { super(new FakeProbe(true, true), new MachineCredentials(Map.<String, String>of()::get,
                Path.of(System.getProperty("java.io.tmpdir"), "sa-test-claude"),
                Path.of(System.getProperty("java.io.tmpdir"), "sa-test-codex"))); }
        @Override public Result fetch(String key, RunCredential credential) throws IOException {
            lastCredential = credential;
            if (error != null) {
                throw new IOException(error);
            }
            return new Result(models, "fake");
        }
    }

    /** Inference double: every model answers except those listed in {@code failing}. */
    private static final class FakeInference extends ProviderInferenceProbe {
        final Set<String> failing = new HashSet<>();
        boolean offline;
        volatile int calls;
        FakeInference() { super(new FakeProbe(true, true)); }
        @Override public void check(String key, String modelId, RunCredential credential) throws IOException {
            synchronized (this) {
                calls++; // models are checked in parallel
            }
            if (offline) {
                throw new ProbeUnreachableException("无法连接 https://gateway（ConnectException）");
            }
            if (failing.contains(modelId)) {
                throw new IOException("HTTP 404: model not found");
            }
        }
    }

    /**
     * Waits until no round of model checks is running for the provider (they run in the background). The queue is
     * drained first: a round queued a moment ago may not have started yet, and the next check would then collide
     * with it and report "already running".
     */
    private static void idle(ProviderService service, String id) {
        service.awaitBackground();
        // Wait until a check is not running and every model has a verdict, then a few quiet polls so a
        // refreshModelsNow task queued on the lookup executor isn't still about to start.
        int quiet = 0;
        for (int i = 0; i < 200; i++) {
            var detail = service.detail(id);
            if (detail.checkingSince() == null && detail.models().stream().allMatch(m -> m.inferStatus() != null)) {
                if (++quiet >= 3) {
                    return;
                }
            } else {
                quiet = 0;
            }
            try { Thread.sleep(25); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
    }

    /** Force-rechecks until the sweep actually runs (not skipped as busy) and reports unreachable. */
    private static boolean awaitUnreachable(ProviderService service, ModelProvider p) {
        for (int i = 0; i < 50; i++) {
            if (!service.refreshInference(p, true)) {
                return true;
            }
            try { Thread.sleep(25); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }

    @Test
    void disabledProviderSkipsRefreshesAndCanBeEnabledAgain() {
        InMemoryStore store = new InMemoryStore();
        FakeInference inference = new FakeInference();
        ProviderService service = service(store, new FakeProbe(true, true), new FakeFetcher(), inference);
        String id = service.add("codex").id();
        service.setEnabled(id, false);
        ModelProvider disabled = store.findById(id).orElseThrow();
        assertThat(disabled.enabled()).isFalse();
        assertThat(service.refreshLocal(disabled)).isSameAs(disabled);
        assertThat(service.refreshModels(disabled)).isSameAs(disabled);
        assertThat(service.refreshInference(disabled)).isTrue();
        assertThat(inference.calls).isZero();
        assertThat(service.setEnabled(id, true).enabled()).isTrue();
    }

    @Test
    void aDefaultOrBackupModelPreventsDisablingItsCli() {
        InMemoryStore store = new InMemoryStore();
        ProviderService service = service(store, new FakeProbe(true, true), new FakeFetcher());
        String id = service.add("codex").id();
        service.refreshModelsNow(id);
        service.setSettings(new SystemSettingStore() {
            @Override public Map<String, String> all() { return Map.of("agent.default-model", "gpt-6-sol"); }
            @Override public void put(String key, String value) { }
        });
        assertThatThrownBy(() -> service.setEnabled(id, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("默认模型/备份模型在这个 CLI 上，先换掉再禁用");
    }

    private static ProviderService service(ModelProviderStore store, ProviderProbe probe, FakeFetcher fetcher) {
        return service(store, probe, fetcher, new FakeInference());
    }

    private static ProviderService service(ModelProviderStore store, ProviderProbe probe, FakeFetcher fetcher,
                                           FakeInference inference) {
        return new ProviderService(store, probe, fetcher, inference, null);
    }

    @Test
    void semverComparison() {
        assertThat(ProviderProbe.semver("2.1.317 (Claude Code)")).contains("2.1.317");
        assertThat(ProviderProbe.semver("codex-cli 0.154.0")).contains("0.154.0");
        // grok's launcher prints an update notice before the CLI's own version; the notice names another release.
        assertThat(ProviderProbe.semver("Update available for @xai-official/grok: 1.0.116 (current 0.1.4). Run: npm i -g @xai-official/grok@latest\nthe-tui 0.1.4\n"))
                .contains("0.1.4");
    }

    @Test
    void addProbesStatusAndRejectsDuplicates() {
        ProviderService service = service(new InMemoryStore(), new FakeProbe(true, true), new FakeFetcher());

        ProviderDto claude = service.add("claude");
        assertThat(claude.installed()).isTrue();
        assertThat(claude.canInfer()).isTrue();
        assertThat(claude.currentVersion()).isEqualTo("1.2.3");
        assertThat(claude.status()).isEqualTo("ok");
        assertThat(service.catalog()).anySatisfy(c -> {
            assertThat(c.key()).isEqualTo("claude");
            assertThat(c.added()).isTrue();
        });

        assertThatThrownBy(() -> service.add("claude")).isInstanceOf(ProviderAlreadyAddedException.class);
    }

    @Test
    void statusReflectsAuth() {
        ProviderService noAuth = service(new InMemoryStore(), new FakeProbe(true, false), new FakeFetcher());
        assertThat(noAuth.add("codex").status()).isEqualTo("no_auth");

        InMemoryStore store = new InMemoryStore();
        ProviderService authed = service(store, new FakeProbe(true, true), new FakeFetcher());
        ProviderDto p = authed.add("claude");
        assertThat(authed.refreshLocal(store.findById(p.id()).orElseThrow()).status()).isEqualTo("ok");
    }

    @Test
    void enabledCodexLoginUpdatesStatusAndAllowsModelChecksWithoutCompanyKey() {
        InMemoryStore store = new InMemoryStore();
        FakeProbe probe = new FakeProbe(true, true);
        FakeInference inference = new FakeInference();
        CredentialService credentials = org.mockito.Mockito.mock(CredentialService.class);
        org.mockito.Mockito.when(credentials.allowsCliLogin("codex")).thenReturn(true);
        org.mockito.Mockito.when(credentials.canChoose("codex")).thenReturn(true);
        org.mockito.Mockito.when(credentials.current("codex")).thenReturn(new CredentialService.Choice(null));
        ProviderService service = new ProviderService(store, probe, new FakeFetcher(), inference, credentials);
        ModelProvider p = new ModelProvider("codex-test", "codex", true, false, false, null, null,
                "no_auth", null, null, null, null, null, java.time.Instant.now(), java.time.Instant.now());
        store.save(p);
        assertThat(service.refreshLocal(p).canInfer()).isTrue();
        ModelProvider fetched = service.refreshModels(p);
        assertThat(fetched.modelsJson()).contains("gpt-6-sol");
        assertThat(service.localLogins()).containsExactly(new ProviderService.LocalLogin("codex", true));
        service.refreshInference(fetched, true);
        assertThat(inference.calls).isGreaterThan(0);
    }

    @Test
    void refreshingLocalCodexLoginModelsUsesItsSubscriptionInsteadOfAnOldKeyCache() {
        InMemoryStore store = new InMemoryStore();
        FakeFetcher fetcher = new FakeFetcher();
        FakeInference inference = new FakeInference();
        CredentialService credentials = org.mockito.Mockito.mock(CredentialService.class);
        org.mockito.Mockito.when(credentials.allowsCliLogin("codex")).thenReturn(true);
        org.mockito.Mockito.when(credentials.current("codex")).thenReturn(new CredentialService.Choice(null));
        ProviderService service = new ProviderService(store, new FakeProbe(true, true), fetcher, inference, credentials);
        ModelProvider provider = new ModelProvider("codex-local-login", "codex", true, true, true, "1.2.3", null,
                "ok", null, null, null, null, null, java.time.Instant.now(), java.time.Instant.now());
        store.save(provider);

        service.refreshLocalLoginModelsNow();

        assertThat(fetcher.lastCredential).isNull();
        assertThat(service.detail(provider.id()).models()).extracting(ProviderModelDto::id).containsExactly("gpt-6-sol");
        assertThat(service.detail(provider.id()).models()).singleElement()
                .satisfies(model -> assertThat(model.canInfer()).isTrue());
        assertThat(inference.calls).isEqualTo(1);
    }

    @Test
    void workerReconnectionRefreshesLocalCodexAndReplacesOldFailure() throws Exception {
        InMemoryStore store = new InMemoryStore();
        FakeFetcher fetcher = new FakeFetcher();
        FakeInference inference = new FakeInference();
        ProviderProbe probe = org.mockito.Mockito.mock(ProviderProbe.class);
        org.mockito.Mockito.when(probe.codexLoggedIn()).thenReturn(true);
        CredentialService credentials = org.mockito.Mockito.mock(CredentialService.class);
        org.mockito.Mockito.when(credentials.allowsCliLogin("codex")).thenReturn(true);
        org.mockito.Mockito.when(credentials.current("codex")).thenReturn(new CredentialService.Choice(null));
        ProviderService service = new ProviderService(store, probe, fetcher, inference, credentials);
        var now = java.time.Instant.now();
        ModelProvider provider = new ModelProvider("codex-worker", "codex", true, true, true, "1", null,
                "ok", null, null, null, null, null, now, now);
        store.save(provider);
        ModelProvider old = service.refreshModels(provider);
        service.markModelsUnavailable(old);
        assertThat(service.detail(provider.id()).models()).singleElement().satisfies(m -> assertThat(m.canInfer()).isFalse());
        org.mockito.Mockito.when(probe.codexLoggedIn())
                .thenThrow(new ProbeUnreachableException("Worker offline")).thenReturn(true);
        assertThat(service.refreshLocalLoginWhenReady()).isFalse();
        assertThat(service.refreshLocalLoginWhenReady()).isTrue();
        assertThat(service.detail(provider.id()).models()).singleElement().satisfies(m -> assertThat(m.canInfer()).isTrue());
        assertThat(fetcher.lastCredential).isNull();
        assertThat(inference.calls).isEqualTo(1);
    }

    @Test
    void losingTheLastApiKeyMakesPreviouslyProbedModelsUnavailable() {
        InMemoryStore store = new InMemoryStore();
        CredentialService credentials = org.mockito.Mockito.mock(CredentialService.class);
        org.mockito.Mockito.when(credentials.hasOwnKey("codex")).thenReturn(true);
        org.mockito.Mockito.when(credentials.hasHealthyKey("codex")).thenReturn(true);
        org.mockito.Mockito.when(credentials.canChoose("codex")).thenReturn(true);
        org.mockito.Mockito.when(credentials.current("codex"))
                .thenReturn(new CredentialService.Choice(new RunCredential("key", null, "secret", true)));
        ProviderService service = new ProviderService(store, new FakeProbe(true, true), new FakeFetcher(), new FakeInference(), credentials);
        ModelProvider provider = new ModelProvider("codex-key-loss", "codex", true, true, true, "1.2.3", null,
                "ok", null, null, null, null, null, java.time.Instant.now(), java.time.Instant.now());
        store.save(provider);

        ModelProvider fetched = service.refreshModels(provider);
        service.refreshInference(fetched, true);
        idle(service, provider.id());
        assertThat(service.detail(provider.id()).models()).singleElement().satisfies(m -> assertThat(m.canInfer()).isTrue());

        org.mockito.Mockito.when(credentials.hasOwnKey("codex")).thenReturn(false);
        org.mockito.Mockito.when(credentials.hasHealthyKey("codex")).thenReturn(false);
        org.mockito.Mockito.when(credentials.canChoose("codex")).thenReturn(false);
        service.refreshModels(store.findById(provider.id()).orElseThrow());

        assertThat(service.detail(provider.id()).models()).singleElement().satisfies(m -> {
            assertThat(m.canInfer()).isFalse();
            assertThat(m.inferError()).isEqualTo("没有可用的 API Key");
        });
    }

    @Test
    void enabledClaudeLoginAsksClaudeNotCodex() {
        InMemoryStore store = new InMemoryStore();
        FakeProbe probe = new FakeProbe(true, false); // codex not logged in
        probe.claudeAuthed = true;
        CredentialService credentials = org.mockito.Mockito.mock(CredentialService.class);
        org.mockito.Mockito.when(credentials.allowsCliLogin("claude")).thenReturn(true);
        ProviderService service = new ProviderService(store, probe, new FakeFetcher(), new FakeInference(), credentials);
        ModelProvider p = new ModelProvider("claude-test", "claude", true, false, false, null, null,
                "no_auth", null, null, null, null, null, java.time.Instant.now(), java.time.Instant.now());
        store.save(p);
        assertThat(service.refreshLocal(p).status()).isNotEqualTo("no_auth");
        probe.claudeAuthed = false;
        assertThat(service.refreshLocal(p).status()).isEqualTo("no_auth");
    }

    @Test
    void canAuthenticateReusesTheLoginProbeButStatusRefreshAsksAfresh() {
        InMemoryStore store = new InMemoryStore();
        FakeProbe probe = new FakeProbe(true, false);
        probe.claudeAuthed = true;
        CredentialService credentials = org.mockito.Mockito.mock(CredentialService.class);
        org.mockito.Mockito.when(credentials.allowsCliLogin("claude")).thenReturn(true);
        ProviderService service = new ProviderService(store, probe, new FakeFetcher(), new FakeInference(), credentials);

        assertThat(service.canAuthenticate("claude")).isTrue();
        probe.claudeAuthed = false;
        assertThat(service.canAuthenticate("claude")).isTrue(); // still the answer from moments ago
    }

    /** Right after a start no Worker is there to check on: that isn't "not signed in", and isn't kept as an answer. */
    @Test
    void aLoginThatCantBeCheckedNowKeepsTheLastStatusAndIsAskedAgain() {
        InMemoryStore store = new InMemoryStore();
        FakeProbe probe = new FakeProbe(true, false);
        probe.claudeAuthed = true;
        CredentialService credentials = org.mockito.Mockito.mock(CredentialService.class);
        org.mockito.Mockito.when(credentials.allowsCliLogin("claude")).thenReturn(true);
        // add() lists models on a background thread; unstubbed, the mock's null Choice threw there.
        org.mockito.Mockito.when(credentials.current("claude")).thenReturn(new CredentialService.Choice(null));
        ProviderService before =new ProviderService(store, probe, new FakeFetcher(), new FakeInference(), credentials);
        String id = before.add("claude").id();
        before.refreshLocal(store.findById(id).orElseThrow());
        assertThat(store.findByKey("claude").orElseThrow().status()).isEqualTo("ok");

        probe.unreachable = true; // restarted: the Workers aren't back yet
        ProviderService after = new ProviderService(store, probe, new FakeFetcher(), new FakeInference(), credentials);
        assertThat(after.canAuthenticate("claude")).isTrue(); // as last checked

        probe.unreachable = false;
        probe.claudeAuthed = false;
        assertThat(after.canAuthenticate("claude")).isFalse(); // asked again once it can be, not a cached guess
    }

    @Test
    void modelListIsStoredAndAFailedRefreshKeepsTheLastGoodList() {
        InMemoryStore store = new InMemoryStore();
        FakeFetcher fetcher = new FakeFetcher();
        ProviderService service = service(store, new FakeProbe(true, true), fetcher);
        String id = service.add("codex").id();

        ProviderDto fetched = service.refreshModelsNow(id);
        assertThat(fetched.models()).extracting(ProviderModelDto::id).containsExactly("gpt-6-sol");
        assertThat(fetched.models().get(0).efforts()).containsExactly("low", "medium", "high");
        assertThat(fetched.modelsError()).isNull();

        fetcher.error = "codex is not installed";
        ProviderDto failed = service.refreshModelsNow(id);
        assertThat(failed.modelsError()).isEqualTo("codex is not installed");
        assertThat(failed.models()).extracting(ProviderModelDto::id).containsExactly("gpt-6-sol");
    }

    @Test
    void codeBuddyKeepsItsWholeBuiltInCatalogue() {
        InMemoryStore store = new InMemoryStore();
        FakeFetcher fetcher = new FakeFetcher();
        fetcher.models = List.of(
                new ProviderModelDto("auto", null, List.of(), null, "none", null, true),
                new ProviderModelDto("glm-5.2", null, List.of(), null, "none", null, true),
                new ProviderModelDto("deepseek-v4-flash", null, List.of(), null, "none", null, true));
        ProviderService service = service(store, new FakeProbe(true, true), fetcher);
        String id = service.add("codebuddy").id();

        ProviderDto fetched = service.refreshModelsNow(id);
        // CodeBuddy's catalogue is its own even though glm / deepseek are other vendors' ids: not filtered out.
        assertThat(fetched.models()).extracting(ProviderModelDto::id)
                .containsExactly("auto", "glm-5.2", "deepseek-v4-flash");
    }

    @Test
    void inferenceCheckIsRecordedPerModelAndSurvivesAListRefresh() {
        InMemoryStore store = new InMemoryStore();
        FakeFetcher fetcher = new FakeFetcher();
        fetcher.models = List.of(
                new ProviderModelDto("claude-good", null, List.of(), null, "none", null, true),
                new ProviderModelDto("claude-listed-only", null, List.of(), null, "none", null, true));
        FakeInference inference = new FakeInference();
        inference.failing.add("claude-listed-only");
        ProviderService service = service(store, new FakeProbe(true, true), fetcher, inference);
        String id = service.add("claude").id();
        service.refreshModelsNow(id);

        // Adding it and refreshing the list each start a round in the background; another round meanwhile isn't
        // started twice. Wait for it.
        service.refreshInference(store.findById(id).orElseThrow());
        idle(service, id);
        assertThat(service.canInfer("claude", "claude-good")).isTrue();
        assertThat(service.canInfer("claude", "claude-listed-only")).isFalse();
        assertThat(service.detail(id).models()).filteredOn(m -> m.id().equals("claude-listed-only"))
                .singleElement().satisfies(m -> {
                    assertThat(m.inferStatus()).isEqualTo("error");
                    assertThat(m.inferError()).contains("404");
                });

        // Re-listing models must not wipe the probe results until the next sweep.
        service.refreshModelsNow(id);
        assertThat(service.canInfer("claude", "claude-good")).isTrue();

        // A sweep that can't reach the gateway is no verdict on the models: they keep their status, and the
        // caller is told to retry soon. Retry: a list-refresh background round may still hold the per-CLI lock.
        idle(service, id);
        inference.offline = true;
        assertThat(awaitUnreachable(service, store.findById(id).orElseThrow())).isTrue();
        assertThat(service.canInfer("claude", "claude-good")).isTrue();
        assertThat(service.canInfer("claude", "claude-listed-only")).isFalse();
        inference.offline = false;
        assertThat(service.refreshInference(store.findById(id).orElseThrow())).isTrue();

        // The scheduled sweep leaves models checked within the hour alone (a restart doesn't re-check them all).
        int calls = inference.calls;
        assertThat(service.refreshInference(store.findById(id).orElseThrow())).isTrue();
        assertThat(inference.calls).isEqualTo(calls);
    }

    @Test
    void checkingEveryModelIncludesOneCheckedBeforeTheClockWasSetBack() {
        InMemoryStore store = new InMemoryStore();
        FakeFetcher fetcher = new FakeFetcher();
        fetcher.models = List.of(new ProviderModelDto("claude-a", null, List.of(), null, "none", null, true));
        FakeInference inference = new FakeInference();
        ProviderService service = service(store, new FakeProbe(true, true), fetcher, inference);
        String id = service.add("claude").id();
        service.refreshModelsNow(id);
        idle(service, id);
        ModelProvider p = store.findById(id).orElseThrow();
        java.time.Instant ahead = java.time.Instant.now().plusSeconds(3600);
        ModelProvider checkedAhead = store.save(p.withModelsJson(service.toJson(
                service.parseModels(p.modelsJson()).stream().map(m -> m.checked(true, null, ahead)).toList())));

        int calls = inference.calls;
        service.refreshInference(checkedAhead, true);

        assertThat(inference.calls).isEqualTo(calls + 1);
    }

    @Test
    void realRunsAndNewModelsDecideChecksInsteadOfTheClock() {
        InMemoryStore store = new InMemoryStore();
        FakeFetcher fetcher = new FakeFetcher();
        fetcher.models = List.of(new ProviderModelDto("claude-a", null, List.of(), null, "none", null, true));
        FakeInference inference = new FakeInference();
        inference.failing.add("claude-a");
        ProviderService service = service(store, new FakeProbe(true, true), fetcher, inference);
        String id = service.add("claude").id();
        service.refreshModelsNow(id);
        idle(service, id);
        assertThat(service.canInfer("claude", "claude-a")).isFalse();

        // A real run that got an answer is the check: the model can run again, without a probe.
        int calls = inference.calls;
        service.answered("claude", "claude-a");
        assertThat(service.canInfer("claude", "claude-a")).isTrue();
        assertThat(inference.calls).isEqualTo(calls);

        // A failed real run doesn't mark it down by itself; it checks the model, and a model checked moments ago
        // isn't checked again (failures come in bursts).
        service.verifySoon("claude", "claude-a");
        idle(service, id);
        assertThat(inference.calls).isEqualTo(calls);
        assertThat(service.canInfer("claude", "claude-a")).isTrue();

        // A manual Refresh means inspect the complete current list, including a model that was checked moments ago.
        fetcher.models = List.of(new ProviderModelDto("claude-a", null, List.of(), null, "none", null, true),
                new ProviderModelDto("claude-b", null, List.of(), null, "none", null, true));
        service.refreshModelsNow(id);
        idle(service, id);
        assertThat(service.canInfer("claude", "claude-b")).isTrue();
        assertThat(inference.calls).isEqualTo(calls + 2);
    }
}
