package com.apexbank.modules.card.infrastructure.security;

import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.PasswordEncoderConfig;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DebitCardSecurityTest {
    private final SecureRandom random = new SecureRandom();
    private final String encryptionKey = secret();
    private final String fingerprintKey = secret();
    private final String pinPepper = secret();
    private final DebitCardSecurity security = create(encryptionKey, fingerprintKey, pinPepper);

    @Test
    void encryptsSimulatedNumbersAndAuthenticatesTheirCardAndAccountContext() throws Exception {
        var card = UUID.randomUUID();
        var account = UUID.randomUUID();
        var number = security.generateNumber(card, account);
        var next = security.generateNumber(card, account);
        byte[] plaintext = decrypt(number.ciphertext(), card, account);
        var digits = new String(plaintext, StandardCharsets.US_ASCII);
        assertThat(digits).matches("0[0-9]{15}").endsWith(number.lastFour());
        assertThat(number.ciphertext()).hasSize(45).isNotEqualTo(next.ciphertext());
        assertThat(new String(number.ciphertext(), StandardCharsets.ISO_8859_1)).doesNotContain(digits);
        assertThat(number.fingerprint()).hasSize(32).isNotEqualTo(next.fingerprint());
        assertThat(number.toString()).doesNotContain(number.lastFour(), digits);
        assertThatThrownBy(() -> decrypt(number.ciphertext(), card, UUID.randomUUID()))
                .isInstanceOf(AEADBadTagException.class);
        number.ciphertext()[44] ^= 1;
        assertThatThrownBy(() -> decrypt(number.ciphertext(), card, account)).isInstanceOf(AEADBadTagException.class);
    }

    @Test
    void saltsAndBindsAnArgon2idCredentialToItsCardAndPepper() {
        var card = UUID.randomUUID();
        String hash = security.hashPin(card, "012847");
        assertThat(hash).startsWith("$argon2id$").doesNotContain("012847");
        assertThat(security.hashPin(card, "012847")).isNotEqualTo(hash);
        assertThat(security.matchesPin(card, "012847", hash)).isTrue();
        assertThat(security.matchesPin(card, "012848", hash)).isFalse();
        assertThat(security.matchesPin(UUID.randomUUID(), "012847", hash)).isFalse();
        assertThat(create(encryptionKey, fingerprintKey, secret()).matchesPin(card, "012847", hash)).isFalse();
    }

    @Test
    void missingSecretsFailClosedAndMalformedOrSharedSecretsAreRejected() {
        var disabled = create("", "", "");
        var card = UUID.randomUUID();
        assertThatThrownBy(() -> disabled.generateNumber(card, UUID.randomUUID()))
                .isInstanceOfSatisfying(ApexBankException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("DEBIT_CARD_SECURITY_UNAVAILABLE"));
        assertThatThrownBy(() -> disabled.hashPin(card, "012847")).isInstanceOf(ApexBankException.class);
        assertThatThrownBy(() -> create(encryptionKey, "", pinPepper)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> create(encryptionKey, encryptionKey, pinPepper))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> create("invalid test configuration", fingerprintKey, pinPepper))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("invalid test configuration");
    }

    private DebitCardSecurity create(String encryption, String fingerprint, String pepper) {
        return new DebitCardSecurity(new PasswordEncoderConfig().passwordEncoder(), encryption, fingerprint, pepper);
    }

    private byte[] decrypt(byte[] encrypted, UUID card, UUID account) throws Exception {
        assertThat(encrypted[0]).isEqualTo((byte) 1);
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(Base64.getDecoder().decode(encryptionKey), "AES"),
                new GCMParameterSpec(128, Arrays.copyOfRange(encrypted, 1, 13)));
        cipher.updateAAD(DebitCardSecurity.numberContext(card, account));
        return cipher.doFinal(encrypted, 13, encrypted.length - 13);
    }

    private String secret() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
