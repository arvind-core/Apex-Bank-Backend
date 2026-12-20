package com.apexbank.modules.customer.application.photo;

import java.util.Optional;
import java.util.UUID;

public interface ProfilePhotoStorage {
    int MAX_BYTES = 2_097_152;
    String JPEG = "image/jpeg";

    Optional<String> destinationFingerprint();

    void put(UUID revision, byte[] jpeg);

    Optional<byte[]> get(UUID revision, int size);

    void delete(UUID revision);

    final class Unavailable extends RuntimeException {
        public Unavailable() {
            super("Profile photo storage is temporarily unavailable.");
        }
    }
}
