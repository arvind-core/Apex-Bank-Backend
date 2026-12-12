package com.apexbank.modules.auth.api.login;

import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.shared.security.AuthenticatedIdentity;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.jwt.enabled", havingValue = "true")
class CurrentIdentityController {
    private final CurrentIdentityService identities;

    CurrentIdentityController(CurrentIdentityService identities) {
        this.identities = identities;
    }

    @GetMapping(path = "/api/v1/auth/me", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CurrentIdentityService.Identity> me(@AuthenticationPrincipal AuthenticatedIdentity identity) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(identities.current(identity));
    }
}
