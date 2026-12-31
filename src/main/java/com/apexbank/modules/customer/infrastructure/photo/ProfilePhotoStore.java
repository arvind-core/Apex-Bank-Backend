package com.apexbank.modules.customer.infrastructure.photo;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class ProfilePhotoStore {
    private final JdbcClient jdbc;

    public Optional<State> findByOwner(UUID owner) {
        return find("c.user_account_id", owner);
    }

    public Optional<State> findByCustomer(UUID customer) {
        return find("c.id", customer);
    }

    private Optional<State> find(String column, UUID id) {
        return jdbc.sql("""
                SELECT c.id, c.user_account_id, c.profile_photo_generation, c.profile_photo_object_key IS NOT NULL AS has_key,
                       c.profile_photo_revision, c.profile_photo_size, c.profile_photo_updated_at,
                       o.sha256, s.destination_fingerprint
                FROM customer c
                LEFT JOIN profile_photo_object o ON o.revision = c.profile_photo_revision AND o.state = 'ACTIVE'
                LEFT JOIN profile_photo_storage s ON s.singleton = o.storage
                WHERE %s = :id
                """.formatted(column)).param("id", id).query((rs, row) -> {
            UUID revision = rs.getObject("profile_photo_revision", UUID.class);
            var updated = rs.getObject("profile_photo_updated_at", OffsetDateTime.class);
            String digest = rs.getString("sha256");
            Photo photo = revision == null || updated == null || digest == null ? null
                    : new Photo(revision, rs.getInt("profile_photo_size"), updated.toInstant(),
                            digest, rs.getString("destination_fingerprint"));
            return new State(rs.getObject("id", UUID.class), rs.getObject("user_account_id", UUID.class),
                    rs.getObject("profile_photo_generation", UUID.class), rs.getBoolean("has_key"), photo);
        }).optional();
    }

    public boolean reserve(UUID revision, String digest, String destination) {
        jdbc.sql("""
                INSERT INTO profile_photo_storage (singleton, destination_fingerprint)
                VALUES (true, :destination) ON CONFLICT DO NOTHING
                """).param("destination", destination).update();
        String binding = jdbc.sql("""
                SELECT destination_fingerprint FROM profile_photo_storage WHERE singleton FOR UPDATE
                """).query(String.class).single();
        if (!binding.equals(destination)) {
            boolean rebound = jdbc.sql("""
                    UPDATE profile_photo_storage SET destination_fingerprint = :destination
                    WHERE singleton AND NOT EXISTS (SELECT 1 FROM profile_photo_object)
                    """).param("destination", destination).update() == 1;
            if (!rebound) {
                return false;
            }
        }
        jdbc.sql("""
                INSERT INTO profile_photo_object (revision, sha256, state, due_at)
                VALUES (:revision, :digest, 'PROVISIONAL', clock_timestamp() + interval '2 minutes')
                """).param("revision", revision).param("digest", digest).update();
        return true;
    }

    public boolean canStartUpload(UUID revision) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM profile_photo_object WHERE revision = :revision
                    AND state = 'PROVISIONAL' AND due_at > clock_timestamp() + interval '90 seconds')
                """).param("revision", revision).query(Boolean.class).single();
    }

    public boolean activate(UUID revision) {
        return jdbc.sql("""
                UPDATE profile_photo_object SET state = 'ACTIVE', due_at = NULL
                WHERE revision = :revision AND state = 'PROVISIONAL' AND due_at > clock_timestamp()
                """).param("revision", revision).update() == 1;
    }

    public void setPhoto(UUID customer, UUID revision, int size, Instant updatedAt) {
        jdbc.sql("""
                UPDATE customer SET profile_photo_generation = :revision, profile_photo_revision = :revision,
                    profile_photo_object_key = 'profile-photos/' || CAST(:revision AS uuid)::text,
                    profile_photo_size = :size, profile_photo_type = 'image/jpeg',
                    profile_photo_updated_at = :updatedAt
                WHERE id = :customer
                """).param("customer", customer).param("revision", revision).param("size", size)
                .param("updatedAt", OffsetDateTime.ofInstant(updatedAt, ZoneOffset.UTC)).update();
    }

    public void clearPhoto(UUID customer, UUID generation) {
        jdbc.sql("""
                UPDATE customer SET profile_photo_generation = :generation, profile_photo_revision = NULL,
                    profile_photo_object_key = NULL, profile_photo_size = NULL,
                    profile_photo_type = NULL, profile_photo_updated_at = NULL
                WHERE id = :customer
                """).param("customer", customer).param("generation", generation).update();
    }

    public void retireActive(UUID revision) {
        int changed = jdbc.sql("""
                UPDATE profile_photo_object SET state = 'RETIRED', due_at = clock_timestamp()
                WHERE revision = :revision AND state = 'ACTIVE'
                """).param("revision", revision).update();
        if (changed != 1) {
            throw new IllegalStateException("Missing active profile photo state");
        }
    }

    @Transactional(timeout = 5)
    public void retireCandidate(UUID revision) {
        // Keep the upload grace period even if PUT failed. The provider may still finish the request.
        jdbc.sql("""
                UPDATE profile_photo_object SET state = 'RETIRED'
                WHERE revision = :revision AND state = 'PROVISIONAL'
                """).param("revision", revision).update();
    }

    @Transactional(timeout = 5)
    public Optional<Claim> claim(String destination, UUID lease) {
        return jdbc.sql("""
                WITH next AS (
                    SELECT o.revision FROM profile_photo_object o
                    JOIN profile_photo_storage s ON s.singleton = o.storage
                    WHERE s.destination_fingerprint = :destination
                        AND o.state <> 'ACTIVE' AND o.due_at <= clock_timestamp()
                        AND NOT EXISTS (SELECT 1 FROM customer c
                            WHERE c.profile_photo_object_key = 'profile-photos/' || o.revision::text)
                    ORDER BY o.due_at, o.revision LIMIT 1 FOR UPDATE OF o SKIP LOCKED
                )
                UPDATE profile_photo_object o SET state = 'RETIRED', lease_id = :lease,
                    due_at = clock_timestamp() + interval '2 minutes', attempts = LEAST(o.attempts + 1, 8)
                FROM next WHERE o.revision = next.revision
                RETURNING o.revision, o.attempts
                """).param("destination", destination).param("lease", lease)
                .query((rs, row) -> new Claim(rs.getObject("revision", UUID.class), lease, rs.getInt("attempts")))
                .optional();
    }

    @Transactional(timeout = 5)
    public void finish(Claim claim, boolean deleted) {
        if (deleted) {
            jdbc.sql("DELETE FROM profile_photo_object WHERE revision = :revision AND lease_id = :lease")
                    .param("revision", claim.revision()).param("lease", claim.lease()).update();
        } else {
            jdbc.sql("""
                    UPDATE profile_photo_object SET lease_id = NULL,
                        due_at = clock_timestamp() + :seconds * interval '1 second'
                    WHERE revision = :revision AND lease_id = :lease
                    """).param("revision", claim.revision()).param("lease", claim.lease())
                    .param("seconds", 15L << claim.attempts()).update();
        }
    }

    public record State(UUID customer, UUID owner, UUID generation, boolean hasKey, Photo photo) {}

    public record Photo(UUID revision, int size, Instant updatedAt, String digest, String destination) {
        @Override
        public String toString() {
            return "StoredProfilePhoto[REDACTED]";
        }
    }

    public record Claim(UUID revision, UUID lease, int attempts) {
        @Override
        public String toString() {
            return "ProfilePhotoCleanupClaim[REDACTED]";
        }
    }
}
