package com.superagent.core.security;

import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecretCipherTest {

    @TempDir
    Path tmp;

    @Test
    void eachCompanysSecretsUseItsOwnKeyAndOnlyOpenInsideIt() {
        Companies store = new Companies();
        store.save(new Company("acme", "Acme", true, null, null, null));
        store.save(new Company("beta", "Beta", true, null, null, null));
        String keyFile = tmp.resolve("secret.key").toString();
        SecretCipher cipher = new SecretCipher("", keyFile, store);

        String sealed = TenantContext.call("acme", () -> cipher.encrypt("s3cret"));
        assertThat(sealed).startsWith("v2:acme:");
        assertThat(store.find("acme").orElseThrow().dataKeyCipher()).startsWith("v1:"); // wrapped by the master key
        assertThatThrownBy(() -> TenantContext.call("beta", () -> cipher.decrypt(sealed)))
                .isInstanceOf(IllegalStateException.class);
        // Relabelling the ciphertext as another company's doesn't open it either: it is bound to its company.
        assertThatThrownBy(() -> TenantContext.call("beta", () -> cipher.decrypt(sealed.replace("v2:acme:", "v2:beta:"))))
                .isInstanceOf(IllegalStateException.class);

        SecretCipher restarted = new SecretCipher("", keyFile, store);
        assertThat(TenantContext.call("acme", () -> restarted.decrypt(sealed))).isEqualTo("s3cret");
        String platform = restarted.encrypt("host"); // no company: the master key
        assertThat(platform).startsWith("v1:");
        assertThat(restarted.decrypt(platform)).isEqualTo("host");
    }

    @Test
    void aNewMasterKeyTakesOverWithoutRewritingAnyCompanysSecrets() {
        Companies store = new Companies();
        store.save(new Company("acme", "Acme", true, null, null, null));
        String oldKey = java.util.Base64.getEncoder().encodeToString(new byte[32]);
        byte[] fresh = new byte[32];
        fresh[0] = 1;
        String newKey = java.util.Base64.getEncoder().encodeToString(fresh);
        SecretCipher before = new SecretCipher(oldKey, tmp.resolve("unused").toString(), store);
        String companySecret = TenantContext.call("acme", () -> before.encrypt("pool-key"));
        String hostSecret = before.encrypt("host");
        String wrappedBefore = store.find("acme").orElseThrow().dataKeyCipher();

        // The new key alone can't open anything the old one sealed.
        SecretCipher newOnly = new SecretCipher(newKey, tmp.resolve("unused").toString(), store);
        assertThatThrownBy(() -> TenantContext.call("acme", () -> newOnly.decrypt(companySecret)))
                .isInstanceOf(IllegalStateException.class);

        // With the old one as "previous": the company's data key moves to the new key, its secrets stay as they are.
        SecretCipher changing = new SecretCipher(newKey, tmp.resolve("unused").toString(), oldKey, store);
        assertThat(changing.rotate()).isEqualTo(1);
        assertThat(store.find("acme").orElseThrow().dataKeyCipher()).isNotEqualTo(wrappedBefore);
        assertThat(changing.rotate()).isZero(); // nothing left on the old key
        assertThat(changing.decrypt(hostSecret)).isEqualTo("host"); // a v1 value still opens meanwhile

        // After the switch the old key isn't needed for company secrets any more.
        SecretCipher after = new SecretCipher(newKey, tmp.resolve("unused").toString(), store);
        assertThat(TenantContext.call("acme", () -> after.decrypt(companySecret))).isEqualTo("pool-key");
    }

    private static final class Companies implements CompanyStore {
        private final Map<String, Company> rows = new ConcurrentHashMap<>();
        @Override public List<Company> list() { return List.copyOf(rows.values()); }
        @Override public Optional<Company> find(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public Company save(Company c) { rows.put(c.id(), c); return c; }
    }
}
