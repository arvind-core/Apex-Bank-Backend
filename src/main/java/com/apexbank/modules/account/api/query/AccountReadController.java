package com.apexbank.modules.account.api.query;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.query.AccountViews.Details;
import com.apexbank.modules.account.application.query.AccountViews.Page;
import com.apexbank.modules.account.application.query.ReadCustomerAccounts;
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
@RequiredArgsConstructor
@RequestMapping(path = "/api/v1/accounts", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AccountHttpEnabled.class)
class AccountReadController {
    private final ReadCustomerAccounts reads;

    @GetMapping
    ResponseEntity<Page> list(@AuthenticationPrincipal AuthenticatedIdentity identity, HttpServletRequest request,
                             @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(reads.list(identity, AccountReadRequest.list(input)));
    }

    @GetMapping("/{accountId}")
    ResponseEntity<Details> details(@AuthenticationPrincipal AuthenticatedIdentity identity, HttpServletRequest request,
                                   @PathVariable String accountId, @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(reads.details(identity, AccountReadRequest.details(accountId, input)));
    }
}
