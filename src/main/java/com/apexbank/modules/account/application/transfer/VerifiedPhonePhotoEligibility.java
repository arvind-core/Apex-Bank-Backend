package com.apexbank.modules.account.application.transfer;

import com.apexbank.modules.account.infrastructure.persistence.AccountReadStore;
import com.apexbank.modules.customer.application.photo.PhonePhotoEligibility;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
class VerifiedPhonePhotoEligibility implements PhonePhotoEligibility {
    private final AccountReadStore reads;

    @Override
    public boolean isCurrent(UUID subject, Mapping mapping) {
        return reads.eligiblePhoneRecipient(mapping.account(), mapping.upi())
                .filter(recipient -> recipient.customer().equals(subject) && recipient.mappedAt().equals(mapping.mappedAt()))
                .isPresent();
    }
}
