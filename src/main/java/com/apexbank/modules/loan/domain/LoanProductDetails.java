package com.apexbank.modules.loan.domain;

import java.time.Instant;
import java.util.UUID;

public record LoanProductDetails(UUID productId, String code, String name, String description, boolean active,
                                 long version, LoanTerms terms, Instant createdAt, Instant updatedAt) {
    public static LoanProductDetails from(LoanProduct product) {
        return new LoanProductDetails(product.getId(), product.getCode(), product.getName(), product.getDescription(),
                product.isActive(), product.getVersion(), product.getTerms(), product.getCreatedAt(), product.getUpdatedAt());
    }
}
