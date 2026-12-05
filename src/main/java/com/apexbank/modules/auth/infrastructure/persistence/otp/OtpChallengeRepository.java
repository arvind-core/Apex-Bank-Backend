package com.apexbank.modules.auth.infrastructure.persistence.otp;

import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface OtpChallengeRepository
        extends JpaRepository<OtpChallenge, UUID> {

    Optional<OtpChallenge> findByChallengeReference(
            UUID challengeReference
    );

    @Transactional(propagation = Propagation.MANDATORY)
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT c
            FROM OtpChallenge c
            WHERE c.userAccount.id = :ownerId
              AND c.purpose = :purpose
              AND c.status IN :statuses
            ORDER BY c.id
            """)
    List<OtpChallenge> findByOwnerAndPurposeForUpdate(
            @Param("ownerId") UUID ownerId,
            @Param("purpose") OtpPurpose purpose,
            @Param("statuses") List<OtpChallengeStatus> statuses
    );

    @Transactional(propagation = Propagation.MANDATORY)
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT c
        FROM OtpChallenge c
        WHERE c.challengeReference = :reference
        """)
    Optional<OtpChallenge> findByChallengeReferenceForUpdate(
            @Param("reference") UUID reference
    );
}