package com.apexbank.modules.customer.application.photo;

import com.apexbank.modules.customer.application.photo.PhonePhotoEligibility.Mapping;
import com.apexbank.modules.customer.application.profile.CustomerProfileIdentity;
import com.apexbank.modules.customer.infrastructure.photo.ProfilePhotoStore;
import com.apexbank.modules.customer.infrastructure.photo.ProfilePhotoStore.Photo;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
class ProfilePhotoAccessState {
    private final CustomerProfileIdentity identities;
    private final ProfilePhotoStore photos;
    private final PhonePhotoEligibility phones;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<Visible> find(AuthenticatedIdentity viewer, UUID subject, UUID revision, Mapping phone) {
        identities.requireEligibleCustomer(viewer);
        var state = subject == null ? photos.findByOwner(viewer.userId()) : photos.findByCustomer(subject);
        return state.filter(row -> row.photo() != null && row.photo().revision().equals(revision))
                .filter(row -> phone == null ? row.owner().equals(viewer.userId())
                        : identities.isEligiblePhotoSubject(row.owner()) && phones.isCurrent(row.customer(), phone))
                .map(row -> new Visible(row.customer(), row.photo()));
    }

    record Visible(UUID subject, Photo photo) {}
}
