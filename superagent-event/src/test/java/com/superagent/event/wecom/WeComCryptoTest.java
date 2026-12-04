package com.superagent.event.wecom;

import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WeComCryptoTest {

    private static final String TOKEN = "QDG6eK";
    private static final String AES_KEY = "jWmYm7qr5nMoAUwZRjGtBxmz3KA1tkAj3ykkR6q2B2C";
    private static final String CORP = "wx5823bf96d3bd56c7";

    @Test
    void aMessageForThisCompanyIsAcceptedAndOneForAnotherIsNot() throws Exception {
        WeComCrypto crypto = new WeComCrypto(TOKEN, AES_KEY, CORP);
        String encrypted = encrypt("<xml><Content>你好</Content></xml>", CORP);
        String signature = crypto.signature("1409659589", "263014780", encrypted);

        assertThat(crypto.valid(signature, "1409659589", "263014780", encrypted)).isTrue();
        assertThat(crypto.decrypt(encrypted)).isEqualTo("<xml><Content>你好</Content></xml>");

        assertThat(crypto.valid("deadbeef", "1409659589", "263014780", encrypted)).isFalse();
        // Signed correctly, but the plaintext says it belongs to another company: never read.
        String foreign = encrypt("secret", "wx0000000000000000");
        assertThat(crypto.decrypt(foreign)).isNull();
    }

    @Test
    void aKeyThatIsNot43CharactersIsRefused() {
        assertThatThrownBy(() -> new WeComCrypto(TOKEN, "too-short", CORP)).isInstanceOf(IllegalArgumentException.class);
    }

    /** The other side of {@link WeComCrypto#decrypt}: random(16) + length(4) + message + corp id, padded, AES-CBC. */
    private static String encrypt(String message, String corpId) throws Exception {
        byte[] key = Base64.getDecoder().decode(AES_KEY + "=");
        byte[] msg = message.getBytes(StandardCharsets.UTF_8);
        byte[] corp = corpId.getBytes(StandardCharsets.UTF_8);
        byte[] plain = new byte[16 + 4 + msg.length + corp.length];
        new Random(7).nextBytes(Arrays.copyOf(plain, 16)); // deterministic random block: the test only reads the message
        plain[16] = (byte) (msg.length >>> 24);
        plain[17] = (byte) (msg.length >>> 16);
        plain[18] = (byte) (msg.length >>> 8);
        plain[19] = (byte) msg.length;
        System.arraycopy(msg, 0, plain, 20, msg.length);
        System.arraycopy(corp, 0, plain, 20 + msg.length, corp.length);
        int pad = 32 - plain.length % 32;
        byte[] padded = Arrays.copyOf(plain, plain.length + pad);
        Arrays.fill(padded, plain.length, padded.length, (byte) pad);

        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(Arrays.copyOfRange(key, 0, 16)));
        return Base64.getEncoder().encodeToString(cipher.doFinal(padded));
    }

    @Test
    void theSignatureIsTheSortedSha1WeComDocuments() throws Exception {
        WeComCrypto crypto = new WeComCrypto(TOKEN, AES_KEY, CORP);
        String[] parts = {TOKEN, "1409659589", "263014780", "abc"};
        Arrays.sort(parts); // WeCom sorts the four, then hashes their concatenation
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1")
                .digest(String.join("", parts).getBytes(StandardCharsets.UTF_8)));
        assertThat(crypto.signature("1409659589", "263014780", "abc")).isEqualTo(expected);
    }
}
