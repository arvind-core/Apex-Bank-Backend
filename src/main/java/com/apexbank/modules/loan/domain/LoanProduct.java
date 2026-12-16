package com.apexbank.modules.loan.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;

@Entity
@Getter
public class LoanProduct {
    @Id
    private UUID id;
    @Column(nullable = false, updatable = false)
    private String code;
    private String name;
    private String description;
    private boolean active;
    @Embedded
    private LoanTerms terms;
    private long version;
    @Column(updatable = false)
    private Instant createdAt;
    private Instant updatedAt;

    protected LoanProduct() {}

    public static LoanProduct create(String code, String name, String description, boolean active,
                                     LoanTerms terms, Instant now) {
        var product = new LoanProduct();
        product.id = UUID.randomUUID();
        product.code = code;
        product.createdAt = now;
        product.updatedAt = now;
        product.revise(name, description, active, terms, now);
        return product;
    }

    public void revise(String name, String description, boolean active, LoanTerms terms, Instant now) {
        this.name = name;
        this.description = description;
        this.active = active;
        this.terms = terms;
        this.updatedAt = now.isBefore(updatedAt) ? updatedAt : now;
        this.version++;
    }
}
