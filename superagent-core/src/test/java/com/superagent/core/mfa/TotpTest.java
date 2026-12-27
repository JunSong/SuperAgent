package com.superagent.core.mfa;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** RFC 6238 vectors: the six-digit codes an authenticator app would show for the same secret and time. */
class TotpTest {

    /** The RFC test secret, the ASCII bytes of "12345678901234567890". */
    private static final String SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    @Test
    void matchesThePublishedVectors() {
        assertThat(Totp.code(SECRET, 1)).isEqualTo("287082");          // T=59, the 8-digit vector 94287082
        assertThat(Totp.code(SECRET, 37037036)).isEqualTo("081804");   // 07081804
        assertThat(Totp.code(SECRET, 37037037)).isEqualTo("050471");   // 14050471
    }

    @Test
    void acceptsTheNeighbouringStepsOnly() {
        String code = Totp.code(SECRET, 10);
        long step = 10L * 30;
        assertThat(Totp.verify(SECRET, code, Instant.ofEpochSecond(step))).isTrue();
        assertThat(Totp.verify(SECRET, code, Instant.ofEpochSecond(step + 30))).isTrue();
        assertThat(Totp.verify(SECRET, code, Instant.ofEpochSecond(step + 90))).isFalse();
        assertThat(Totp.verify(SECRET, "000000", Instant.ofEpochSecond(step))).isFalse();
        assertThat(Totp.verify(SECRET, null, Instant.ofEpochSecond(step))).isFalse();
    }

    @Test
    void base32RoundTrips() {
        byte[] bytes = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        assertThat(Base32.encode(bytes)).isEqualTo(SECRET);
        assertThat(Base32.decode(SECRET)).isEqualTo(bytes);
    }

    @Test
    void aFreshSecretIsUsableAndTheUriCarriesIt() {
        String secret = Totp.newSecret();
        assertThat(secret).hasSizeGreaterThanOrEqualTo(32);
        String uri = Totp.otpauthUri("SuperAgent", "ada", secret);
        assertThat(uri).startsWith("otpauth://totp/").contains("secret=" + secret).contains("issuer=SuperAgent");
        String branded = Totp.otpauthUri("Acme", "ada", secret, "https://ai.acme.com/api/v1/branding/logo");
        assertThat(branded).contains("otpauth://totp/Acme%3Aada").contains("issuer=Acme")
                .contains("image=https%3A%2F%2Fai.acme.com%2Fapi%2Fv1%2Fbranding%2Flogo");
    }
}
