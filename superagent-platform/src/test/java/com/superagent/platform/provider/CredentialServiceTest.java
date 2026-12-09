package com.superagent.platform.provider;

import com.superagent.api.provider.CredentialDto;
import com.superagent.api.provider.CredentialRequests;
import com.superagent.core.chat.RunCredential;
import com.superagent.core.provider.ModelProvider;
import com.superagent.core.provider.ModelProviderStore;
import com.superagent.core.provider.ProviderCredential;
import com.superagent.core.provider.ProviderCredentialStore;
import com.superagent.core.security.SecretCipher;
import com.superagent.runtime.cli.CliPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CredentialServiceTest {

    @org.junit.jupiter.api.BeforeEach
    void inCompany() {
        // The host's company: the only one that may fall back to the machine's own environment / CLI login.
        com.superagent.core.tenant.TenantContext.set(com.superagent.core.tenant.Company.DEFAULT_ID);
    }

    @org.junit.jupiter.api.AfterEach
    void leaveCompany() {
        com.superagent.core.tenant.TenantContext.clear();
    }

    private static final class InMemoryPool implements ProviderCredentialStore {
        final Map<String, ProviderCredential> rows = new LinkedHashMap<>();
        @Override public List<ProviderCredential> list(String key) {
            return rows.values().stream().filter(c -> c.providerKey().equals(key))
                    .sorted(Comparator.comparingInt(ProviderCredential::priority)).toList();
        }
        @Override public Optional<ProviderCredential> find(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public void save(ProviderCredential c) {
            rows.put(c.id(), c);
            if (c.keyHash() != null) {
                hashes.add(c.keyHash());
            }
        }
        final Set<String> hashes = new HashSet<>();
        @Override public void delete(String id) { rows.remove(id); }
        @Override public Set<String> knownKeyHashes(String key) { return new HashSet<>(hashes); }
    }

    /** Keys listed in {@code down} fail their check (e.g. quota exhausted); the rest answer. */
    private static class FakeProbe extends ProviderInferenceProbe {
        final Set<String> down = new HashSet<>();
        FakeProbe(Path tmp) { super(new ProviderProbe(new CliPaths(tmp.resolve("node").toString()))); }
        @Override public void check(String key, String model, RunCredential c) throws IOException {
            if (c != null && down.contains(c.apiKey())) {
                throw new IOException("HTTP 429: quota exceeded");
            }
        }
        @Override public void checkKey(String key, String model, RunCredential c) throws IOException {
            check(key, model, c);
        }
    }

    @TempDir
    Path tmp;

    @Test
    void codexUsesOnlyAKeyCheckedForTheModelOrAnActuallySignedInLocalLogin() {
        var svc = new CredentialService(new InMemoryPool(), mock(ModelProviderStore.class),
                new SecretCipher("", tmp.resolve("routing.key").toString()), new FakeProbe(tmp), null);
        var keys = mock(com.superagent.platform.apikey.ApiKeyService.class);
        svc.setApiKeys(keys);
        var providers = mock(ProviderService.class);
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<ProviderService> lookup = mock(org.springframework.beans.factory.ObjectProvider.class);
        when(lookup.getIfAvailable()).thenReturn(providers);
        svc.setModelProviders(lookup);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "codexCliLogin", true);
        when(providers.localLogins()).thenReturn(List.of(new ProviderService.LocalLogin("codex", false)));
        assertThatThrownBy(() -> svc.current("codex", "gpt-6.1-terra"))
                .isInstanceOf(CredentialService.NoCompanyKeyException.class);
        when(providers.localLogins()).thenReturn(List.of(new ProviderService.LocalLogin("codex", true)));
        assertThat(svc.current("codex", "gpt-6.1-terra").credential()).isNull();
        var credential = new RunCredential("pool:verified", "https://relay.example/v1", "key", true);
        when(keys.poolCredential("codex", "gpt-6.1-terra"))
                .thenReturn(Optional.of(new com.superagent.platform.apikey.ApiKeyService.PoolCredential("verified", "openai", credential)));
        assertThat(svc.current("codex", "gpt-6.1-terra").credential()).isEqualTo(credential);
    }

    @Test
    void machineLoginsAreOptInPerCliAndCompanyKeyTakesPriority() {
        InMemoryPool pool = new InMemoryPool();
        ModelProviderStore providers = mock(ModelProviderStore.class);
        when(providers.findByKey(anyString())).thenReturn(Optional.empty());
        CredentialService svc = new CredentialService(pool, providers,
                new SecretCipher("", tmp.resolve("secret.key").toString()), new FakeProbe(tmp), null);
        assertThatThrownBy(() -> svc.current("codex")).isInstanceOf(CredentialService.NoCompanyKeyException.class);
        assertThat(svc.canChoose("codex")).isFalse();
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "codexCliLogin", true);
        assertThat(svc.canChoose("codex")).isTrue();
        assertThat(svc.current("codex").credential()).isNull();
        // The machine's login is the operator's: another company never runs on it.
        assertThat(com.superagent.core.tenant.TenantContext.call("acme", () -> svc.canChoose("codex"))).isFalse();
        assertThatThrownBy(() -> svc.current("claude")).isInstanceOf(CredentialService.NoCompanyKeyException.class);
        svc.add("codex", new CredentialRequests.Save("company", "", "test-company-key", false, null));
        assertThat(svc.current("codex").credential().apiKey()).isEqualTo("test-company-key");

        // Claude Code's subscription login has its own switch, off unless turned on.
        assertThat(svc.canChoose("claude")).isFalse();
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "claudeCliLogin", true);
        assertThat(svc.canChoose("claude")).isTrue();
        assertThat(svc.current("claude").credential()).isNull();
    }

    @Test
    void runsUseTheBestHealthyKeyFailOverOnAnEndpointErrorAndReturnOnceItRecovers() {
        InMemoryPool pool = new InMemoryPool();
        ModelProviderStore providers = mock(ModelProviderStore.class);
        when(providers.findByKey(anyString())).thenReturn(Optional.of(new ModelProvider("p", "claude", true, true, true,
                null, null, "ok", null, "[{\"id\":\"claude-x\",\"inferStatus\":\"ok\"}]", null, null, Instant.now(), Instant.now())));
        FakeProbe probe = new FakeProbe(tmp);
        CredentialService svc = new CredentialService(pool, providers,
                new SecretCipher("", tmp.resolve("secret.key").toString()), probe, null);

        // Every company runs on its own keys only, never the machine's: without one it is told to add one.
        assertThatThrownBy(() -> svc.current("claude")).isInstanceOf(CredentialService.NoCompanyKeyException.class);
        assertThatThrownBy(() -> com.superagent.core.tenant.TenantContext.call("acme", () -> svc.current("claude")))
                .isInstanceOf(CredentialService.NoCompanyKeyException.class);
        assertThat(svc.list("claude")).isEmpty(); // the key page still opens, to add the first one
        String main = svc.add("claude", new CredentialRequests.Save("官方", "", "sk-ant-main-0000000001", false, null)).id();
        String relay = svc.add("claude", new CredentialRequests.Save("中转", "https://relay.example/", "relay-token-000000002", true, null)).id();
        svc.awaitChecks(); // the checks add() queued: otherwise one could write "ok" over the failures marked below
        assertThat(svc.current("claude").credential().apiKey()).isEqualTo("sk-ant-main-0000000001");
        // No endpoint of its own: sent to the official address explicitly, never left to the server's CLI config.
        assertThat(svc.current("claude").credential().baseUrl()).isEqualTo("https://api.anthropic.com");

        // The page sees masked keys, and only the company's own.
        List<CredentialDto> listed = svc.list("claude");
        assertThat(listed).extracting(CredentialDto::keyHint).first().isEqualTo("sk-a…0001");
        assertThat(listed.get(1).baseUrl()).isEqualTo("https://relay.example");
        assertThat(listed).hasSize(2);

        // A quota error is the key's fault: mark it, retry on the relay. A bad request is not: no switch.
        assertThat(svc.failover("claude", svc.current("claude"), "API Error: 400 prompt is too long")).isEmpty();
        CredentialService.Choice next = svc.failover("claude", svc.current("claude"), "API Error: 429 rate_limit_error").orElseThrow();
        assertThat(next.id()).isEqualTo(relay);
        assertThat(svc.current("claude").id()).isEqualTo(relay);

        // The relay fails too: nothing healthy left, so it stays on the company's best key (never the machine's).
        assertThat(svc.failover("claude", next, "connect ECONNREFUSED").orElseThrow().id()).isEqualTo(main);

        // The periodic check sees the main key answer again (and the relay still down): back to priority order.
        probe.down.add("relay-token-000000002");
        svc.checkAll();
        assertThat(svc.current("claude").id()).isEqualTo(main);
        assertThat(pool.find(relay).orElseThrow().status()).isEqualTo(ProviderCredential.ERROR);
    }

    @Test
    void onlyErrorsAnotherKeyCouldFixCountAsEndpointFailures() {
        assertThat(EndpointFailures.isEndpointFailure("Failed to authenticate: OAuth session expired and could not be refreshed")).isTrue();
        assertThat(EndpointFailures.isEndpointFailure("API Error: 529 {\"type\":\"overloaded_error\"}")).isTrue();
        assertThat(EndpointFailures.isEndpointFailure("unexpected status 401 Unauthorized")).isTrue();
        assertThat(EndpointFailures.isEndpointFailure("API Error: 404 model: claude-nope not found")).isFalse();
        assertThat(EndpointFailures.isEndpointFailure("Bash failed: line 500 of build.log")).isFalse();
    }

    @Test
    void theMachinesKeysAreImportedOnceFirstIntoAnEmptyPoolAndADeletedOneStaysDeleted() {
        InMemoryPool pool = new InMemoryPool();
        ModelProviderStore providers = mock(ModelProviderStore.class);
        when(providers.findByKey(anyString())).thenReturn(Optional.empty());
        MachineCredentials machine = new MachineCredentials(
                Map.of("ANTHROPIC_API_KEY", "sk-ant-from-env-000001", "ANTHROPIC_BASE_URL", "https://gw.example")::get,
                tmp.resolve("claude"), tmp.resolve("codex"));
        CredentialService svc = new CredentialService(pool, providers,
                new SecretCipher("", tmp.resolve("secret.key").toString()), new FakeProbe(tmp), machine);

        CredentialService.MachineImport first = svc.importMachine("claude");
        assertThat(first.found()).isEqualTo(1);
        assertThat(first.added()).isEqualTo(1);
        assertThat(first.sources()).contains("~/.claude/settings.json");   // says where a key would come from
        CredentialDto imported = svc.list("claude").get(0);
        assertThat(imported.source()).isEqualTo(ProviderCredential.MACHINE);
        assertThat(imported.baseUrl()).isEqualTo("https://gw.example");
        assertThat(imported.current()).isTrue();             // runs keep using what they used before
        CredentialService.MachineImport again = svc.importMachine("claude");
        assertThat(again.found()).isEqualTo(1);               // the key is still on the machine
        assertThat(again.added()).isZero();                   // but the pool already has it: nothing new

        // Adding the same key by hand is refused; deleting the imported one keeps it out for good.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> svc.add("claude",
                new CredentialRequests.Save("dup", "", "sk-ant-from-env-000001", false, null)))
                .isInstanceOf(IllegalArgumentException.class);
        svc.delete("claude", imported.id());
        CredentialService.MachineImport afterDelete = svc.importMachine("claude");
        assertThat(afterDelete.found()).isEqualTo(1);          // found on the machine
        assertThat(afterDelete.added()).isZero();              // but a deleted key stays deleted
        assertThat(afterDelete.deleted()).isEqualTo(1);        // and the admin is told it was a deleted one

        // The server's own keys are the operator's: a self-registered company can't import them.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> com.superagent.core.tenant.TenantContext.call("acme",
                () -> svc.importMachine("claude"))).isInstanceOf(MachineImportForbiddenException.class);

        // A stored key never follows a new address unless it is typed again (else it'd be sent wherever that points).
        String own = svc.add("claude", new CredentialRequests.Save("own", "", "sk-ant-own-key-0000003", false, null)).id();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> svc.update("claude", own,
                new CredentialRequests.Save(null, "https://attacker.example", "", null, null)))
                .hasMessageContaining("重新填写 Key");
        assertThat(svc.update("claude", own, new CredentialRequests.Save("renamed", "", "", null, null)).label())
                .isEqualTo("renamed"); // same address: the stored key stays
    }

    /** A model the endpoint retired must not fail the key: the check moves on to the next model. */
    @Test
    void aRetiredModelDoesNotFailTheKeyWhenTheNextModelAnswers() {
        InMemoryPool pool = new InMemoryPool();
        ModelProviderStore providers = mock(ModelProviderStore.class);
        String models = "[{\"id\":\"retired-model\",\"inferStatus\":\"error\"},{\"id\":\"live-model\",\"inferStatus\":\"error\"}]";
        when(providers.findByKey("claude")).thenReturn(Optional.of(new ModelProvider("p1", "claude", true, true, true,
                null, null, "ok", Instant.now(), models, null, Instant.now(), Instant.now(), Instant.now())));
        MachineCredentials machine = new MachineCredentials(Map.<String, String>of()::get, tmp.resolve("claude"), tmp.resolve("codex"));
        CredentialService svc = new CredentialService(pool, providers,
                new SecretCipher("", tmp.resolve("secret.key").toString()),
                new FakeProbe(tmp) {
                    @Override public void checkKey(String key, String model, RunCredential c) throws IOException {
                        if ("retired-model".equals(model)) {
                            throw new ProviderInferenceProbe.ModelGoneException("HTTP 404: 该模型已下线");
                        }
                    }
                }, machine);

        CredentialDto added = svc.add("claude", new CredentialRequests.Save("k", "", "sk-test-000001", false, null));
        ProviderCredential checked = svc.check(pool.find(added.id()).orElseThrow());
        assertThat(checked.status()).isEqualTo(ProviderCredential.OK);
    }

    @Test
    void vendorKeyCheckWithNoModelListDoesNotNpe() {
        InMemoryPool pool = new InMemoryPool();
        ModelProviderStore providers = mock(ModelProviderStore.class);
        when(providers.findByKey("deepseek")).thenReturn(Optional.empty());
        CredentialService svc = new CredentialService(pool, providers,
                new SecretCipher("", tmp.resolve("secret.key").toString()), new FakeProbe(tmp), null);
        CredentialDto added = svc.add("deepseek",
                new CredentialRequests.Save("ds", "", "sk-deepseek-test-000001", true, null));
        ProviderCredential checked = svc.check(pool.find(added.id()).orElseThrow());
        assertThat(checked.status()).isEqualTo(ProviderCredential.OK);
    }

    @Test
    void aRejectedTokenIsMarkedFailingBeforeAnyModelIsListedAndRunsAndModelsMoveToTheNextToken() {
        InMemoryPool pool = new InMemoryPool();
        ModelProviderStore providers = mock(ModelProviderStore.class);
        when(providers.findByKey(anyString())).thenReturn(Optional.empty()); // no model list yet
        Set<String> rejected = java.util.concurrent.ConcurrentHashMap.newKeySet();
        rejected.add("pt-rejected-000001");
        FakeProbe probe = new FakeProbe(tmp) {
            @Override public void checkKey(String key, String model, RunCredential c) throws IOException {
                if (rejected.contains(c.apiKey())) {
                    throw new IOException("Failed to authenticate: the token was rejected");
                }
            }
        };
        CredentialService svc = new CredentialService(pool, providers,
                new SecretCipher("", tmp.resolve("secret.key").toString()), probe, null);

        // Saving: the check that follows marks the refused token, and runs move on to the next one.
        CredentialDto bad = svc.add("qoder", new CredentialRequests.Save("bad", "", "pt-rejected-000001", false, null));
        CredentialDto mine = svc.add("qoder", new CredentialRequests.Save("mine", "", "pt-valid-0000000002", false, null));
        CredentialDto spare = svc.add("qoder", new CredentialRequests.Save("spare", "", "pt-valid-0000000003", false, null));
        svc.awaitChecks();
        assertThat(pool.find(bad.id()).orElseThrow().status()).isEqualTo(ProviderCredential.ERROR);
        assertThat(pool.find(bad.id()).orElseThrow().lastError()).contains("rejected");
        assertThat(svc.current("qoder").id()).isEqualTo(mine.id());

        // Revoked later and checked by hand: the model list follows the token now in use.
        List<String> switched = new java.util.concurrent.CopyOnWriteArrayList<>();
        svc.onSwitch("test", switched::add);
        rejected.add("pt-valid-0000000002");
        assertThat(svc.checkNow("qoder", mine.id()).status()).isEqualTo(ProviderCredential.ERROR);
        assertThat(svc.current("qoder").id()).isEqualTo(spare.id());
        assertThat(switched).containsExactly("qoder");
    }
}
