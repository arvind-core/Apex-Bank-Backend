package com.apexbank.modules.customer.application.photo;

import com.apexbank.modules.customer.application.photo.PhonePhotoEligibility.Mapping;
import com.apexbank.modules.customer.infrastructure.photo.ProfilePhotoStore.Photo;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.NEVER)
public class ProfilePhotoAccess {
    public static final String VIEW_ROOT = "/api/v1/customer-profile-photos/view/";

    private final ProfilePhotoAccessState state;
    private final ProfilePhotoGrantStore grants;
    private final ProfilePhotoStorage storage;

    public Metadata self(AuthenticatedIdentity viewer, UUID revision) {
        return issue(viewer, null, revision, null);
    }

    public Metadata written(AuthenticatedIdentity viewer, ProfilePhotoLifecycle.Result result) {
        Metadata view = result.active() ? issue(viewer, null, result.revision(), null) : Metadata.unavailable();
        return view.available() ? view : new Metadata(false, null, result.updatedAt(), null);
    }

    public Metadata phone(AuthenticatedIdentity viewer, UUID subject, UUID revision, Mapping mapping) {
        return issue(viewer, subject, revision, mapping);
    }

    public byte[] view(AuthenticatedIdentity viewer, String token) {
        if (viewer == null || viewer.userId() == null) {
            throw unavailable();
        }
        var grant = grants.resolve(token, viewer.userId()).orElseThrow(ProfilePhotoAccess::unavailable);
        var first = visible(viewer, grant.subject(), grant.revision(), grant.phone())
                .orElseThrow(ProfilePhotoAccess::unavailable);
        try {
            var photo = first.photo();
            byte[] bytes = storage.get(photo.revision(), photo.size()).filter(content -> verified(photo, content))
                    .orElseThrow(ProfilePhotoAccess::unavailable);
            // A replacement, removal or mapping change during the download invalidates this grant.
            if (!grants.current(grant) || visible(viewer, grant.subject(), grant.revision(), grant.phone()).isEmpty()) {
                throw unavailable();
            }
            return bytes;
        } catch (ProfilePhotoStorage.Unavailable failure) {
            throw unavailable();
        }
    }

    private Metadata issue(AuthenticatedIdentity viewer, UUID subject, UUID revision, Mapping mapping) {
        return visible(viewer, subject, revision, mapping)
                .flatMap(row -> grants.issue(viewer.userId(), row.subject(), revision, mapping)
                        .map(grant -> new Metadata(true, VIEW_ROOT + grant.token(), row.photo().updatedAt(),
                                mapping == null ? null : grant.expiresAt())))
                .orElseGet(Metadata::unavailable);
    }

    private Optional<ProfilePhotoAccessState.Visible> visible(AuthenticatedIdentity viewer, UUID subject, UUID revision,
                                                               Mapping phone) {
        if (revision == null) {
            return Optional.empty();
        }
        var destination = storage.destinationFingerprint();
        if (destination.isEmpty()) {
            return Optional.empty();
        }
        try {
            return state.find(viewer, subject, revision, phone)
                    .filter(row -> destination.get().equals(row.photo().destination()));
        } catch (ApexBankException | DataAccessException | TransactionException unavailable) {
            return Optional.empty();
        }
    }

    private static boolean verified(Photo photo, byte[] content) {
        return content.length == photo.size() && content.length >= 4
                && content[0] == (byte) 255 && content[1] == (byte) 216
                && content[content.length - 2] == (byte) 255 && content[content.length - 1] == (byte) 217
                && ProfilePhotoImages.sha256(content).equals(photo.digest());
    }

    private static ApexBankException unavailable() {
        return new ApexBankException("PROFILE_PHOTO_NOT_FOUND", HttpStatus.NOT_FOUND, "Profile photo is unavailable.");
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Metadata(boolean available, String url, Instant updatedAt, Instant expiresAt) {
        public static Metadata unavailable() {
            return new Metadata(false, null, null, null);
        }

        @Override
        public String toString() {
            return "ProfilePhotoMetadata[REDACTED]";
        }
    }
}
