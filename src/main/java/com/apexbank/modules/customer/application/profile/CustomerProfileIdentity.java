package com.apexbank.modules.customer.application.profile;

import com.apexbank.shared.security.AuthenticatedIdentity;

/** Resolves the login ID of an eligible customer in the current transaction. */
public interface CustomerProfileIdentity {
    String requireLoginId(AuthenticatedIdentity identity);
}
