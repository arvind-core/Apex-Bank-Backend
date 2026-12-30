package com.apexbank.modules.account.api.lifecycle;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.lifecycle.AccountLifecycle;
import com.apexbank.modules.account.application.lifecycle.AccountLifecycle.State;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Operation;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.Collections;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AccountHttpEnabled.class)
class AccountLifecycleController {
    private static final String ACCOUNT = "/api/v1/accounts/{accountId}";
    private static final String MANAGED_ACCOUNT = "/api/v1/manager/branches/{branchId}/accounts/{accountId}";
    private static final String VERIFICATION = ACCOUNT + "/lifecycle-verification";
    private static final String JSON = MediaType.APPLICATION_JSON_VALUE;

    private final AccountLifecycle lifecycle;
    private final Environment environment;

    @PostMapping(path = VERIFICATION, consumes = JSON, produces = JSON)
    ResponseEntity<Challenge> start(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable UUID accountId,
                                    @RequestBody Start body, HttpServletRequest request) {
        if (body.operation() == null) {
            throw invalid();
        }
        String key = idempotencyKey(request);
        return response(lifecycle.start(actor, accountId, body.operation(), hours(body.durationHours()), key,
                AuthHttpActivation.requireTrustedClientIp(environment, request)));
    }

    @PostMapping(path = VERIFICATION + "/{challengeId}/verify", consumes = JSON, produces = JSON)
    ResponseEntity<Challenge> verify(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable UUID accountId,
                                     @PathVariable UUID challengeId, @RequestBody Verify body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (body.code() == null || !body.code().isString()) {
            throw invalid();
        }
        return response(lifecycle.verify(actor, accountId, challengeId, body.code().stringValue(),
                AuthHttpActivation.requireTrustedClientIp(environment, request)));
    }

    @PostMapping(path = ACCOUNT + "/suspend", consumes = JSON, produces = JSON)
    ResponseEntity<State> suspend(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable UUID accountId,
                                  @RequestBody Suspend body, HttpServletRequest request) {
        String key = idempotencyKey(request);
        return response(lifecycle.changeCustomer(actor, accountId, Operation.SUSPEND, hours(body.durationHours()), key,
                body.verificationChallengeId()));
    }

    @PostMapping(path = ACCOUNT + "/reactivate", consumes = JSON, produces = JSON)
    ResponseEntity<State> reactivate(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable UUID accountId,
                                     @RequestBody Reactivate body, HttpServletRequest request) {
        return response(lifecycle.changeCustomer(actor, accountId, Operation.REACTIVATE, null, idempotencyKey(request),
                body.verificationChallengeId()));
    }

    @PostMapping(path = MANAGED_ACCOUNT + "/suspension", consumes = JSON, produces = JSON)
    ResponseEntity<State> suspendByManager(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable UUID branchId, @PathVariable UUID accountId, @RequestBody ManagerSuspend body,
            HttpServletRequest request) {
        String key = idempotencyKey(request);
        var duration = body.duration();
        Integer value = duration == null ? null : hours(duration.value());
        Duration requested = value == null || duration.unit() == null ? null : switch (duration.unit()) {
            case HOURS -> Duration.ofHours(value);
            case DAYS -> Duration.ofDays(value);
        };
        return response(lifecycle.changeManager(actor, branchId, accountId, Operation.SUSPEND, requested, body.reason(), key));
    }

    @PostMapping(path = MANAGED_ACCOUNT + "/reactivation", produces = JSON)
    ResponseEntity<State> reactivateByManager(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable UUID branchId, @PathVariable UUID accountId, HttpServletRequest request) {
        return response(lifecycle.changeManager(actor, branchId, accountId, Operation.REACTIVATE, null, null,
                idempotencyKey(request)));
    }

    private static String idempotencyKey(HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        return keys.size() == 1 ? keys.getFirst() : null;
    }

    private static Integer hours(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new ApexBankException("SUSPENSION_DURATION_INVALID", HttpStatus.BAD_REQUEST,
                    "Suspension duration must be a whole number.");
        }
        return value.intValue();
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid account lifecycle request.");
    }

    private static <T> ResponseEntity<T> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    record Start(Operation operation, JsonNode durationHours) {}
    record Verify(JsonNode code) {}
    record Suspend(JsonNode durationHours, UUID verificationChallengeId) {}
    record Reactivate(UUID verificationChallengeId) {}
    record ManagerSuspend(ManagerDuration duration, String reason) {}
    record ManagerDuration(JsonNode value, Unit unit) {}
    enum Unit { HOURS, DAYS }
}
