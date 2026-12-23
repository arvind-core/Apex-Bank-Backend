package com.apexbank.modules.auth.application.token;

import com.apexbank.modules.auth.domain.identity.UserRole;

import java.time.Instant;
import java.util.UUID;

public interface TokenOperations {

    IssuedToken issueAccessToken(
            UUID userId,
            UserRole role
    );

    IssuedToken issueCustomerSessionAccessToken(UUID userId, String refreshToken);

    IssuedToken issueManagerAccessToken(UUID userId, UUID generation);

    IssuedToken issueRefreshToken(
            UUID userId,
            long authRevision
    );

    VerifiedRefreshToken verifyRefreshToken(
            String token
    );

    /** Checks the signed identity of an expired credential for logout only. */
    VerifiedRefreshToken verifyRefreshTokenForLogout(String token);

    record IssuedToken(
            String tokenValue,
            Instant expiresAt
    ) {

        @Override
        public String toString() {
            return "IssuedToken[tokenValue=REDACTED]";
        }
    }

    record VerifiedRefreshToken(
            UUID userId,
            UUID tokenId,
            long authRevision,
            Instant issuedAt,
            Instant expiresAt
    ) {

        @Override
        public String toString() {
            return "VerifiedRefreshToken[REDACTED]";
        }
    }

    final class InvalidTokenException
            extends RuntimeException {

        public InvalidTokenException() {
            super("Invalid authentication token");
        }
    }
}
