package com.apexbank.modules.account.api.opening;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.opening.CreatedAccount;
import com.apexbank.modules.account.application.opening.OpenCustomerAccount;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.util.Collections;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AccountHttpEnabled.class)
class AccountOpeningController {
    private final OpenCustomerAccount opening;
    private final JsonMapper json;

    @PostMapping(path = "/api/v1/accounts", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CreatedAccount> open(@AuthenticationPrincipal AuthenticatedIdentity identity,
            HttpServletRequest request, InputStream input, @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (!query.isEmpty()) {
            throw AccountOpeningRequest.invalid();
        }
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        String key = keys.size() == 1 ? keys.getFirst() : null;
        var body = AccountOpeningRequest.read(json, input);
        var account = opening.open(identity, key, body.type(), body.branchId());
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(account);
    }
}
