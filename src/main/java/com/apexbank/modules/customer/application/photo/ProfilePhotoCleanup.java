package com.apexbank.modules.customer.application.photo;

import java.util.function.BooleanSupplier;
import com.apexbank.modules.customer.infrastructure.photo.ProfilePhotoStore;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProfilePhotoCleanup {
    private final ProfilePhotoStore photos;
    private final ProfilePhotoStorage storage;

    @Transactional(propagation = Propagation.NEVER)
    public int removeInactiveBatch() {
        return removeInactiveBatch(() -> true);
    }

    @Transactional(propagation = Propagation.NEVER)
    public int removeInactiveBatch(BooleanSupplier canStart) {
        var destination = storage.destinationFingerprint();
        if (destination.isEmpty()) {
            return 0;
        }
        int removed = 0;
        for (int attempt = 0; attempt < 8 && canStart.getAsBoolean(); attempt++) {
            var next = photos.claim(destination.get(), UUID.randomUUID());
            if (next.isEmpty()) {
                break;
            }
            var claim = next.get();
            boolean deleted;
            try {
                storage.delete(claim.revision());
                deleted = true;
            } catch (ProfilePhotoStorage.Unavailable failure) {
                deleted = false;
            }
            photos.finish(claim, deleted);
            if (deleted) {
                removed++;
            }
        }
        return removed;
    }
}
