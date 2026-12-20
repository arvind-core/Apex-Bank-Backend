package com.apexbank.modules.organization.api.query;

import com.apexbank.modules.organization.application.query.ManagerCustomerViews.*;
import com.apexbank.modules.organization.application.query.OrganizationViews.Page;
import com.apexbank.modules.organization.application.query.ReadManagerCustomers;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/v1/manager/branches/{branchId}", produces = MediaType.APPLICATION_JSON_VALUE)
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(OrganizationReadHttpEnabled.class)
class ManagerCustomersController {
    private final ReadManagerCustomers customers;

    @GetMapping("/customers")
    ResponseEntity<Page<Customer>> list(@AuthenticationPrincipal AuthenticatedIdentity identity, @PathVariable String branchId,
            HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var query = OrganizationRequest.customers(input);
        return ok(customers.list(identity, OrganizationRequest.id(branchId), query.search(), query.page()));
    }

    @GetMapping("/customers/{customerId}")
    ResponseEntity<Detail> detail(@AuthenticationPrincipal AuthenticatedIdentity identity, @PathVariable String branchId,
            @PathVariable String customerId, HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        OrganizationRequest.requireEmpty(input);
        return ok(customers.detail(identity, OrganizationRequest.id(branchId), OrganizationRequest.id(customerId)));
    }

    @GetMapping("/customers/{customerId}/accounts")
    ResponseEntity<Accounts> accounts(@AuthenticationPrincipal AuthenticatedIdentity identity, @PathVariable String branchId,
            @PathVariable String customerId, HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        OrganizationRequest.requireEmpty(input);
        return ok(customers.accounts(identity, OrganizationRequest.id(branchId), OrganizationRequest.id(customerId)));
    }

    @GetMapping("/customer-activity")
    ResponseEntity<Page<Activity>> activity(@AuthenticationPrincipal AuthenticatedIdentity identity, @PathVariable String branchId,
            HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return ok(customers.activity(identity, OrganizationRequest.id(branchId), OrganizationRequest.activity(input)));
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
