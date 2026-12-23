package com.apexbank.modules.auth.infrastructure.persistence.otp;

import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface OtpChallengeRepository
        extends JpaRepository<OtpChallenge, UUID> {

    @Modifying(flushAutomatically = true)
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            WITH expired AS (
                SELECT challenge.id
                FROM otp_challenge AS challenge
                WHERE challenge.expires_at <= :cutoff
                  AND NOT EXISTS (
                      SELECT 1 FROM recovered_login_id_delivery AS delivery
                      WHERE delivery.challenge_id = challenge.id
                  )
                ORDER BY challenge.expires_at
                LIMIT :batchSize FOR UPDATE OF challenge SKIP LOCKED
            )
            DELETE FROM otp_challenge AS challenge USING expired
            WHERE challenge.id = expired.id AND challenge.expires_at <= :cutoff
            """, nativeQuery = true)
    int deleteExpiredBatch(@Param("cutoff") Instant cutoff, @Param("batchSize") int batchSize);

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
            WHERE c.userAccount.id = :ownerId
              AND c.purpose IN :purposes
              AND c.status IN :statuses
            """)
    Optional<OtpChallenge> findActiveEmailChangeForUpdate(
            @Param("ownerId") UUID ownerId,
            @Param("purposes") List<OtpPurpose> purposes,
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


    @Transactional(propagation = Propagation.MANDATORY)
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT c
            FROM OtpChallenge c
            WHERE c.challengeReference = :reference AND c.userAccount.id = :ownerId
            """)
    Optional<OtpChallenge> findOwnedChallengeForUpdate(@Param("reference") UUID reference, @Param("ownerId") UUID ownerId);

    @Transactional(propagation = Propagation.MANDATORY)
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<OtpChallenge> findByUserAccount_IdAndPurposeAndIdempotencyKey(UUID ownerId, OtpPurpose purpose, String idempotencyKey);

    @Transactional(readOnly = true)
    Optional<OtpChallenge> findOneByUserAccount_IdAndPurposeAndIdempotencyKey(UUID ownerId, OtpPurpose purpose, String idempotencyKey);

    @Transactional(readOnly = true)
    @Query("""
            SELECT c
            FROM OtpChallenge c
            WHERE c.userAccount.id = :ownerId
              AND c.purpose = :purpose
              AND c.status IN :statuses
            ORDER BY c.id
            """)
    List<OtpChallenge> findByOwnerAndPurpose(
            @Param("ownerId") UUID ownerId,
            @Param("purpose") OtpPurpose purpose,
            @Param("statuses") List<OtpChallengeStatus> statuses
    );

    @Transactional(readOnly = true)
    @Query(
            value = """
                    SELECT *
                    FROM otp_challenge
                    WHERE purpose = :purpose
                      AND context_payload ->> 'recoveryIdentityDigest'
                          = :digest
                      AND status IN ('PENDING', 'VERIFIED')
                    ORDER BY id
                    """,
            nativeQuery = true
    )
    List<OtpChallenge> findByRecoveryIdentity(
            @Param("purpose") String purpose,
            @Param("digest") String digest
    );

    @Transactional(propagation = Propagation.MANDATORY)
    @Query(
            value = """
                    SELECT *
                    FROM otp_challenge
                    WHERE purpose = :purpose
                      AND context_payload ->> 'recoveryIdentityDigest'
                          = :digest
                      AND status IN ('PENDING', 'VERIFIED')
                    ORDER BY id
                    FOR UPDATE
                    """,
            nativeQuery = true
    )
    List<OtpChallenge> findByRecoveryIdentityForUpdate(
            @Param("purpose") String purpose,
            @Param("digest") String digest
    );

    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            SELECT *
            FROM otp_challenge
            WHERE purpose = :purpose
              AND context_payload ->> 'recoveryIdentityDigest' = :digest
              AND status IN ('PENDING', 'VERIFIED')
              AND expires_at > :now
            ORDER BY id
            FOR UPDATE
            """, nativeQuery = true)
    List<OtpChallenge> findUnexpiredRecoveryIdentityForUpdate(
            @Param("purpose") String purpose,
            @Param("digest") String digest,
            @Param("now") Instant now
    );

    @Transactional(propagation = Propagation.MANDATORY)
    @Query(
            value = """
                    SELECT 1
                    FROM pg_advisory_xact_lock(CAST(:lockKey AS bigint))
                    """,
            nativeQuery = true
    )
    int acquireRecoveryIdentityLock(
            @Param("lockKey") long lockKey
    );
}
