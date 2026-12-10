package com.apexbank.modules.auth.infrastructure.persistence.otp;

import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
@Transactional
class OtpChallengeRepositoryIntegrationTest {

    private static final Instant NOW =
            Instant.parse("2026-11-30T10:00:00Z");

    @Autowired
    private OtpChallengeRepository repository;

    @Autowired
    private UserAccountRepository userAccountRepository;

    @Autowired
    private EntityManager entityManager;

    @Test
    void savesAndRetrievesChallengeByInternalId() {

        OtpChallenge saved = repository.saveAndFlush(
                createChallenge()
        );

        UUID id = saved.getId();

        assertThat(id).isNotNull();

        entityManager.clear();

        assertThat(repository.findById(id))
                .hasValueSatisfying(loaded -> {
                    assertThat(loaded.getId()).isEqualTo(id);

                    assertThat(loaded.getChallengeReference())
                            .isEqualTo(saved.getChallengeReference());

                    assertThat(loaded.getStatus())
                            .isEqualTo(OtpChallengeStatus.PENDING);
                });
    }

    @Test
    void retrievesChallengeByPublicReference() {

        OtpChallenge first = repository.saveAndFlush(
                createChallenge()
        );

        OtpChallenge second = repository.saveAndFlush(
                createChallenge()
        );

        UUID reference = first.getChallengeReference();

        entityManager.clear();

        assertThat(repository.findByChallengeReference(reference))
                .hasValueSatisfying(loaded -> {
                    assertThat(loaded.getId())
                            .isEqualTo(first.getId());

                    assertThat(loaded.getId())
                            .isNotEqualTo(second.getId());

                    assertThat(loaded.getChallengeReference())
                            .isEqualTo(reference);
                });

        assertThat(repository.findByChallengeReference(first.getId()))
                .isEmpty();
    }

    @Test
    void returnsEmptyForUnknownChallengeReference() {

        assertThat(repository.findByChallengeReference(
                UUID.randomUUID()
        )).isEmpty();
    }

    private OtpChallenge createChallenge() {
        UserAccount userAccount =
                userAccountRepository.saveAndFlush(
                        UserAccount.create(
                                "otp-test-" + UUID.randomUUID(),
                                "test-password-hash",
                                UserRole.CUSTOMER,
                                NOW
                        )
                );

        return OtpChallenge.create(
                UUID.randomUUID(),
                userAccount,
                OtpPurpose.LOGIN,
                "customer@example.com",
                null,
                "test-otp-hash",
                null,
                null,
                NOW.plusSeconds(600),
                NOW
        );
    }
}
