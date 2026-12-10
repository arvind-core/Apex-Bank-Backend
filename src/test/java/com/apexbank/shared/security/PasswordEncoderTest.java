package com.apexbank.shared.security;

import com.apexbank.TestcontainersConfiguration;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
class PasswordEncoderTest {

    @Autowired
    private ApplicationContext applicationContext;

    @Test
    void providesArgon2idPasswordEncoderWithApprovedParameters() {
        var encoders = applicationContext.getBeansOfType(
                PasswordEncoder.class
        );

        assertThat(encoders).hasSize(1);

        PasswordEncoder passwordEncoder = encoders.values().iterator().next();

        assertThat(passwordEncoder)
                .isInstanceOf(Argon2PasswordEncoder.class);

        String rawPassword = "Test-Only-Password!2026";

        String firstHash = passwordEncoder.encode(rawPassword);
        String secondHash = passwordEncoder.encode(rawPassword);

        assertThat(firstHash)
                .isNotBlank()
                .isNotEqualTo(rawPassword)
                .isNotEqualTo(secondHash);

        assertThat(passwordEncoder.matches(rawPassword, firstHash))
                .isTrue();

        assertThat(passwordEncoder.matches(rawPassword, secondHash))
                .isTrue();

        assertThat(passwordEncoder.matches("Incorrect-Password", firstHash)).isFalse();

        String[] firstParts = firstHash.split("\\$", -1);
        String[] secondParts = secondHash.split("\\$", -1);

        assertThat(firstParts).hasSize(6);
        assertThat(secondParts).hasSize(6);

        assertThat(firstParts[1]).isEqualTo("argon2id");
        assertThat(firstParts[2]).isEqualTo("v=19");
        assertThat(firstParts[3])
                .isEqualTo("m=19456,t=2,p=1");

        assertThat(Base64.getDecoder().decode(firstParts[4]))
                .hasSize(16);

        assertThat(Base64.getDecoder().decode(firstParts[5]))
                .hasSize(32);

        assertThat(firstParts[4])
                .isNotEqualTo(secondParts[4]);
    }
}