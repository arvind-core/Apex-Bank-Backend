package com.apexbank.modules.account.api.mapping;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.mapping.ManageCustomUpis;
import com.apexbank.modules.upi.application.CustomUpis.Details;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.account.api.AccountPaymentRequest.invalid;
import static com.apexbank.modules.account.api.AccountPaymentRequest.payload;
import static com.apexbank.modules.account.api.AccountPaymentRequest.text;
import static com.apexbank.modules.account.api.AccountPaymentRequest.uuid;

@RestController
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AccountHttpEnabled.class)
class CustomUpisController {
    private static final String PATH = "/api/v1/upis";
    private static final String JSON = MediaType.APPLICATION_JSON_VALUE;
    private final ManageCustomUpis upis;
    private final JsonMapper json;

    @GetMapping(path = PATH, produces = JSON)
    ResponseEntity<Items> list(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request)
            throws IOException {
        requireEmptyRequest(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Items(upis.list(actor)));
    }

    @PostMapping(path = "/api/v1/accounts/{accountId}/upis", consumes = JSON, produces = JSON)
    ResponseEntity<Details> create(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String accountId,
                                    HttpServletRequest request, InputStream body) {
        var input = payload(json, request, body, Set.of("prefix"));
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        String key = keys.size() == 1 ? keys.getFirst() : null;
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(upis.create(actor, uuid(accountId), text(input, "prefix"), key));
    }

    @DeleteMapping(PATH + "/{upiId}")
    ResponseEntity<Void> delete(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String upiId,
                                HttpServletRequest request) throws IOException {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getInputStream().read() != -1 || request.getQueryString() != null
                && !"confirmScheduledPaymentDeletion=true".equals(request.getQueryString())) {
            throw invalid();
        }
        upis.delete(actor, uuid(upiId), request.getQueryString() != null);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(path = PATH + "/{upiId}/set-primary", produces = JSON)
    ResponseEntity<Details> setPrimary(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String upiId,
                                        HttpServletRequest request) throws IOException {
        requireEmptyRequest(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(upis.setPrimary(actor, uuid(upiId)));
    }

    private static void requireEmptyRequest(HttpServletRequest request) throws IOException {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null || request.getInputStream().read() != -1) {
            throw invalid();
        }
    }

    record Items(List<Details> items) {}
}
