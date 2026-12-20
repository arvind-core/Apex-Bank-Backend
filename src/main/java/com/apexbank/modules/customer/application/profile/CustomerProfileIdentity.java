package com.apexbank.modules.customer.application.profile;

import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.UUID;

/** Authoritative identity checks for customer profile use cases. */
public interface CustomerProfileIdentity {
    /** Revalidates the customer and returns the immutable login ID. */
    String requireEligibleCustomer(AuthenticatedIdentity identity);

    /** Checks a recorded customer as the subject of a display grant. */
    boolean isEligiblePhotoSubject(UUID userId);

    /** Locks the user account before the caller takes any customer lock. */
    void lockEligibleCustomer(AuthenticatedIdentity identity);

    /** Locks an eligible customer account as the subject of a review, without authenticating as that customer. */
    boolean lockEligibleReviewOwner(UUID userId);
}
