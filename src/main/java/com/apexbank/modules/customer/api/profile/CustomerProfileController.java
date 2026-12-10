package com.apexbank.modules.customer.api.profile;

import com.apexbank.modules.customer.application.preferences.CustomerPreferencesService;
import com.apexbank.modules.customer.application.profile.CurrentCustomerProfile;
import com.apexbank.modules.customer.application.profile.UpdateCustomerNickname;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.io.InputStream;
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
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(CustomerProfileController.HttpEnabled.class)
@RequiredArgsConstructor
class CustomerProfileController {
    private final CurrentCustomerProfile profiles;
    private final UpdateCustomerNickname nicknames;
    private final CustomerPreferencesService preferences;
    private final JsonMapper json;

    @GetMapping(path = "/api/v1/customers/me", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CurrentCustomerProfile.Profile> me(@AuthenticationPrincipal AuthenticatedIdentity identity) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(profiles.read(identity));
    }

    @PatchMapping(path = "/api/v1/customers/me", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<UpdateCustomerNickname.Result> updateNickname(
            @AuthenticationPrincipal AuthenticatedIdentity identity, InputStream body) {
        var update = NicknameUpdateRequest.parse(json, body);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(nicknames.update(identity, update.nickname()));
    }

    @GetMapping(path = "/api/v1/customers/me/preferences", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CustomerPreferencesService.Preferences> preferences(
            @AuthenticationPrincipal AuthenticatedIdentity identity) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(preferences.read(identity));
    }

    @PatchMapping(path = "/api/v1/customers/me/preferences", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CustomerPreferencesService.Preferences> updatePreferences(
            @AuthenticationPrincipal AuthenticatedIdentity identity, InputStream body) {
        var update = PreferencesUpdateRequest.parse(json, body);
        var result = preferences.update(identity, update.marketingEmailEnabled(), update.nonCriticalTelegramEnabled());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.customerProfile(context.getEnvironment());
        }
    }
}
