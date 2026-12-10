package com.apexbank.modules.customer.application.profile;

import com.apexbank.shared.security.AuthenticatedIdentity;

/** Authoritative identity checks for customer profile use cases. */
public interface CustomerProfileIdentity {
    String requireLoginId(AuthenticatedIdentity identity);

    /** Locks the user account before the caller takes any customer lock. */
    void lockEligibleCustomer(AuthenticatedIdentity identity);
}
