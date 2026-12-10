package com.apexbank.modules.customer.api.profile;

import com.apexbank.modules.customer.application.profile.CurrentCustomerProfile;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(CustomerProfileController.HttpEnabled.class)
@RequiredArgsConstructor
class CustomerProfileController {
    private final CurrentCustomerProfile profiles;

    @GetMapping(path = "/api/v1/customers/me", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CurrentCustomerProfile.Profile> me(@AuthenticationPrincipal AuthenticatedIdentity identity) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(profiles.read(identity));
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.customerProfile(context.getEnvironment());
        }
    }
}
