package com.apexbank.modules.finance.api.central;

import java.io.InputStream;
import java.util.Collections;

import com.apexbank.modules.finance.application.central.InjectCentralFunds;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping(path = "/api/v1/admin/ledger/central", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(CentralLedgerController.HttpEnabled.class)
class CentralLedgerController {
    private final InjectCentralFunds injections;
    private final JsonMapper json;

    CentralLedgerController(InjectCentralFunds injections, JsonMapper json) {
        this.injections = injections;
        this.json = json;
    }

    @PostMapping(path = "/injections", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<InjectCentralFunds.Result> inject(@AuthenticationPrincipal AuthenticatedIdentity identity,
                                                      HttpServletRequest request, InputStream input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var headers = Collections.list(request.getHeaders("Idempotency-Key"));
        String key = headers.size() == 1 ? headers.getFirst() : null;
        var body = InjectionRequest.read(json, input);
        var result = injections.inject(identity, key, body.amount(), body.reason());
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(result);
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.centralLedger(context.getEnvironment());
        }
    }
}
