package com.apexbank.modules.auth.domain.identity;

import java.util.Base64;

/** Validates the approved stored Argon2id format before invoking the encoder. */
public final class AuthenticationPasswordHash {
    private static final String SUPPORTED_HASH_PREFIX =
            "$argon2id$v=19$m=19456,t=2,p=1$";

    private static final int SALT_LENGTH_BYTES = 16;

    private static final int HASH_LENGTH_BYTES = 32;

    private static final int MAX_STORED_HASH_LENGTH = 255;

    private AuthenticationPasswordHash() { }

    public static boolean supports(
            String encodedPassword
    ) {

        if (encodedPassword == null
                || encodedPassword.length()
                > MAX_STORED_HASH_LENGTH
                || !encodedPassword.startsWith(
                SUPPORTED_HASH_PREFIX
        )) {

            return false;
        }

        String encodedMaterial =
                encodedPassword.substring(
                        SUPPORTED_HASH_PREFIX.length()
                );

        String[] parts =
                encodedMaterial.split("\\$", -1);

        return parts.length == 2

                && isCanonicalBase64(
                parts[0],
                SALT_LENGTH_BYTES
        )

                && isCanonicalBase64(
                parts[1],
                HASH_LENGTH_BYTES
        );
    }

    private static boolean isCanonicalBase64(
            String encoded,
            int expectedLength
    ) {

        try {

            byte[] decoded =
                    Base64.getDecoder().decode(encoded);

            return decoded.length == expectedLength

                    && Base64.getEncoder()
                    .withoutPadding()
                    .encodeToString(decoded)
                    .equals(encoded);

        } catch (IllegalArgumentException exception) {

            return false;
        }
    }

}
