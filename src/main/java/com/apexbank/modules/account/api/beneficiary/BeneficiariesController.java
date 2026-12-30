package com.apexbank.modules.account.api.beneficiary;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.beneficiary.Beneficiaries;
import com.apexbank.modules.account.application.beneficiary.Beneficiaries.Details;
import com.apexbank.modules.account.application.beneficiary.Beneficiaries.Page;
import com.apexbank.modules.account.application.beneficiary.Beneficiaries.Verification;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.account.api.AccountPaymentRequest.ifsc;
import static com.apexbank.modules.account.api.AccountPaymentRequest.invalid;
import static com.apexbank.modules.account.api.AccountPaymentRequest.number;
import static com.apexbank.modules.account.api.AccountPaymentRequest.optionalText;
import static com.apexbank.modules.account.api.AccountPaymentRequest.payload;
import static com.apexbank.modules.account.api.AccountPaymentRequest.text;
import static com.apexbank.modules.account.api.AccountPaymentRequest.uuid;

@RestController
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AccountHttpEnabled.class)
class BeneficiariesController {
    private static final String PATH = "/api/v1/beneficiaries";
    private static final String JSON = MediaType.APPLICATION_JSON_VALUE;
    private final Beneficiaries beneficiaries;
    private final JsonMapper json;
    private final Environment environment;

    @PostMapping(path = PATH + "/verify-recipient", consumes = JSON, produces = JSON)
    ResponseEntity<Verification> verify(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                        HttpServletRequest request, InputStream body) {
        var input = payload(json, request, body, Set.of("accountNumber", "ifsc"));
        return response(HttpStatus.OK, beneficiaries.verifyRecipient(actor, number(input, "accountNumber"),
                ifsc(input, "ifsc"), AuthHttpActivation.requireTrustedClientIp(environment, request)));
    }

    @PostMapping(path = PATH + "/challenges/{challengeId}/verify", consumes = JSON, produces = JSON)
    ResponseEntity<?> verifyOtp(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String challengeId,
                                HttpServletRequest request, InputStream body) {
        var input = payload(json, request, body, Set.of("code"));
        return response(HttpStatus.OK, beneficiaries.verifyOtp(actor, uuid(challengeId), text(input, "code"),
                AuthHttpActivation.requireTrustedClientIp(environment, request)));
    }

    @PostMapping(path = PATH, consumes = JSON, produces = JSON)
    ResponseEntity<Details> create(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                    InputStream body) {
        var input = payload(json, request, body, Set.of("verificationId", "verificationChallengeId"));
        return response(HttpStatus.CREATED, beneficiaries.create(actor, uuid(text(input, "verificationId")),
                uuid(text(input, "verificationChallengeId"))));
    }

    @GetMapping(path = PATH, produces = JSON)
    ResponseEntity<Page> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                              @RequestParam MultiValueMap<String, String> params) {
        if (!Set.of("page", "pageSize").containsAll(params.keySet()) || params.values().stream().anyMatch(v -> v.size() != 1)) {
            throw invalid();
        }
        int page = integer(params.getFirst("page"), 0);
        int size = integer(params.getFirst("pageSize"), 20);
        if (size < 1 || size > 100) {
            throw invalid();
        }
        return response(HttpStatus.OK, beneficiaries.list(actor, page, size));
    }

    @GetMapping(path = PATH + "/{id}", produces = JSON)
    ResponseEntity<Details> get(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String id,
                               @RequestParam MultiValueMap<String, String> params) {
        if (!params.isEmpty()) {
            throw invalid();
        }
        return response(HttpStatus.OK, beneficiaries.get(actor, uuid(id)));
    }

    @PatchMapping(path = PATH + "/{id}", consumes = JSON, produces = JSON)
    ResponseEntity<Details> rename(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String id,
                                  HttpServletRequest request, InputStream body) {
        var input = payload(json, request, body, Set.of("nickname"));
        if (!input.has("nickname")) {
            throw invalid();
        }
        return response(HttpStatus.OK, beneficiaries.rename(actor, uuid(id), optionalText(input, "nickname")));
    }

    @DeleteMapping(PATH + "/{id}")
    ResponseEntity<Void> delete(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String id,
                                HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null) {
            throw invalid();
        }
        beneficiaries.delete(actor, uuid(id));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private static int integer(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        if (!value.matches("[0-9]{1,10}")) {
            throw invalid();
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw invalid();
        }
    }

    private static <T> ResponseEntity<T> response(HttpStatus status, T result) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(result);
    }
}
