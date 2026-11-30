package com.apexbank.modules.auth.infrastructure.persistence;

import com.apexbank.modules.auth.domain.OtpChallenge;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OtpChallengeRepository
        extends JpaRepository<OtpChallenge, UUID> {

    Optional<OtpChallenge> findByChallengeReference(
            UUID challengeReference
    );
}
