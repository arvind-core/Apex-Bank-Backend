package com.apexbank.modules.customer.application.photo;

import com.apexbank.modules.customer.infrastructure.photo.ProfilePhotoStore;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.io.InputStream;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import com.apexbank.shared.scheduling.WakeRegistrationUnavailable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProfilePhotoLifecycle {
    private final ProfilePhotoTransactions transactions;
    private final ProfilePhotoStore photos;
    private final ProfilePhotoStorage storage;
    private final ProfilePhotoImages images;

    @Transactional(propagation = Propagation.NEVER)
    public Result upload(AuthenticatedIdentity actor, boolean create, String key, InputStream input, String mediaType) {
        IdempotencyService.digestKey(key);
        var expected = transactions.snapshot(actor);
        var image = images.normalize(input, mediaType);
        var fingerprint = RequestFingerprint.builder("PROFILE_PHOTO_UPLOAD")
                .text("file", image.originalDigest()).build();
        UUID candidate = UUID.randomUUID();
        var write = new ProfilePhotoTransactions.Write(actor, key, fingerprint, create, candidate, expected);
        var replay = transactions.reserve(write, ProfilePhotoImages.sha256(image.jpeg()), storage.destinationFingerprint());
        if (replay.isPresent()) {
            return replay.get();
        }

        try {
            if (!photos.canStartUpload(candidate)) {
                throw unavailable();
            }
            storage.put(candidate, image.jpeg());
            return transactions.complete(write, image.jpeg().length);
        } catch (ProfilePhotoStorage.Unavailable failure) {
            retire(candidate);
            throw unavailable();
        } catch (DataAccessException | TransactionException failure) {
            // The transaction may have committed before the connection failed.
            try {
                var committed = transactions.confirm(write);
                if (committed.isPresent()) {
                    retire(candidate);
                    return committed.get();
                }
            } catch (DataAccessException | TransactionException stillUnavailable) {
                // The provisional row remains recoverable if the database is unreachable.
            }
            retire(candidate);
            throw unavailable();
        } catch (RuntimeException failure) {
            retire(candidate);
            throw failure;
        }
    }

    @Transactional(propagation = Propagation.NEVER)
    public void remove(AuthenticatedIdentity actor, String key) {
        if (key != null) {
            IdempotencyService.digestKey(key);
        }
        UUID decision = UUID.randomUUID();
        try {
            transactions.remove(actor, key, decision);
        } catch (DataAccessException | TransactionException failure) {
            try {
                if (transactions.confirmRemoval(actor, key, decision)) {
                    return;
                }
            } catch (DataAccessException | TransactionException stillUnavailable) {
                // A keyed retry can still recover the original committed receipt.
            }
            throw unavailable();
        }
    }

    private void retire(UUID candidate) {
        try {
            photos.retireCandidate(candidate);
        } catch (DataAccessException | WakeRegistrationUnavailable failure) {
            // Recovery uses the original provisional deadline when this write cannot be made.
        }
    }

    static ApexBankException unavailable() {
        return new ApexBankException("PROFILE_PHOTO_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Profile photo storage is temporarily unavailable.");
    }

    public record Result(UUID revision, Instant updatedAt, boolean active) {
        @Override
        public String toString() {
            return "ProfilePhotoResult[REDACTED]";
        }
    }
}
