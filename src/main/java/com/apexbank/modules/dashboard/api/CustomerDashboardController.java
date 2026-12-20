package com.apexbank.modules.dashboard.api;

import com.apexbank.modules.dashboard.application.CustomerDashboard;
import com.apexbank.modules.dashboard.application.CustomerDashboard.Snapshot;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(CustomerDashboardHttpEnabled.class)
class CustomerDashboardController {
    private final CustomerDashboard dashboard;

    @GetMapping(path = "/api/v1/customers/me/dashboard", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Snapshot> get(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null && !request.getQueryString().isEmpty()) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "The dashboard takes no query parameters.");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(dashboard.get(actor));
    }
}
