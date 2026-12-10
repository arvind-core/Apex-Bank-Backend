package com.apexbank.modules.idempotency.infrastructure.persistence;

import com.apexbank.modules.idempotency.domain.record.IdempotencyRecord;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface IdempotencyRecordRepository extends JpaRepository<IdempotencyRecord, UUID> {

    @Modifying(flushAutomatically = true)
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            WITH expired AS (
                SELECT id FROM idempotency_record
                WHERE expires_at <= :cutoff
                ORDER BY expires_at
                LIMIT :batchSize FOR UPDATE SKIP LOCKED
            )
            DELETE FROM idempotency_record AS record USING expired
            WHERE record.id = expired.id AND record.expires_at <= :cutoff
            """, nativeQuery = true)
    int deleteExpiredBatch(@Param("cutoff") Instant cutoff, @Param("batchSize") int batchSize);

    @Modifying(flushAutomatically = true)
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(
            value = """
                    INSERT INTO idempotency_record (
                        id,
                        user_account_id,
                        registration_challenge_reference,
                        operation_type,
                        idempotency_key_digest,
                        request_fingerprint,
                        status,
                        created_at,
                        updated_at,
                        expires_at
                    )
                    VALUES (
                        :id,
                        CAST(:userAccountId AS uuid),
                        CAST(:registrationReference AS uuid),
                        :operationType,
                        :keyDigest,
                        :fingerprint,
                        'PROCESSING',
                        :now,
                        :now,
                        :expiresAt
                    )
                    ON CONFLICT ON CONSTRAINT
                        uk_idempotency_record_scope
                    DO NOTHING
                    """,
            nativeQuery = true
    )
    int insertProcessingRecord(
            @Param("id") UUID id,
            @Param("userAccountId") UUID userAccountId,
            @Param("registrationReference") UUID registrationReference,
            @Param("operationType") String operationType,
            @Param("keyDigest") String keyDigest,
            @Param("fingerprint") String fingerprint,
            @Param("now") Instant now,
            @Param("expiresAt") Instant expiresAt
    );

    @Transactional(propagation = Propagation.MANDATORY)
    @Query(
            value = """
                    SELECT *
                    FROM idempotency_record
                    WHERE user_account_id
                        IS NOT DISTINCT FROM
                        CAST(:userAccountId AS uuid)
                      AND registration_challenge_reference
                        IS NOT DISTINCT FROM
                        CAST(:registrationReference AS uuid)
                      AND operation_type = :operationType
                      AND idempotency_key_digest = :keyDigest
                    FOR UPDATE
                    """,
            nativeQuery = true
    )
    Optional<IdempotencyRecord> findScopedRecordForUpdate(
            @Param("userAccountId") UUID userAccountId,
            @Param("registrationReference") UUID registrationReference,
            @Param("operationType") String operationType,
            @Param("keyDigest") String keyDigest
    );
}