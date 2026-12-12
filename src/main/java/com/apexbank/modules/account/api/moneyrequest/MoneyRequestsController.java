package com.apexbank.modules.account.api.moneyrequest;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.moneyrequest.MoneyRequests;
import com.apexbank.modules.account.application.moneyrequest.MoneyRequests.Direction;
import com.apexbank.modules.account.application.moneyrequest.MoneyRequests.Page;
import com.apexbank.modules.account.application.moneyrequest.MoneyRequests.View;
import com.apexbank.modules.upi.application.UpiRecipients;
import com.apexbank.modules.upi.application.UpiRecipients.Kind;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.util.Collections;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.account.api.AccountPaymentRequest.invalid;
import static com.apexbank.modules.account.api.AccountPaymentRequest.optionalText;
import static com.apexbank.modules.account.api.AccountPaymentRequest.payload;
import static com.apexbank.modules.account.api.AccountPaymentRequest.text;
import static com.apexbank.modules.account.api.AccountPaymentRequest.uuid;

@RestController
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AccountHttpEnabled.class)
class MoneyRequestsController {
    private static final String PATH = "/api/v1/money-requests";
    private static final String JSON = MediaType.APPLICATION_JSON_VALUE;
    private final MoneyRequests requests;
    private final UpiRecipients upis;
    private final JsonMapper json;

    @PostMapping(path = PATH, consumes = JSON, produces = JSON)
    ResponseEntity<View> create(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                InputStream input) {
        var body = payload(json, request, input, Set.of("requesterUpiId", "payerUpiId", "payerPhoneNumber", "amount", "remark"));
        var requesterUpi = uuid(text(body, "requesterUpiId"));
        String payerUpi = optionalText(body, "payerUpiId");
        String phone = optionalText(body, "payerPhoneNumber");
        if ((payerUpi == null) == (phone == null)) {
            throw invalid();
        }
        var amount = body.path("amount");
        if (!amount.isNumber()) {
            throw MoneyRequests.invalidAmount();
        }
        var address = payerUpi == null ? upis.address(phone, Kind.PHONE) : upis.address(payerUpi, Kind.UPI);
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        try {
            var result = requests.create(actor, requesterUpi, address, amount.decimalValue(),
                    optionalText(body, "remark"), keys.size() == 1 ? keys.getFirst() : null);
            return response(HttpStatus.CREATED, result);
        } catch (TransientDataAccessException conflict) {
            throw new ApexBankException("MONEY_REQUEST_CONCURRENT_CONFLICT", HttpStatus.CONFLICT,
                    "A concurrent change interrupted money request creation.");
        }
    }

    @GetMapping(path = PATH, produces = JSON)
    ResponseEntity<Page> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                              @RequestParam MultiValueMap<String, String> params) {
        if (!Set.of("direction", "status", "page", "pageSize").containsAll(params.keySet())
                || params.values().stream().anyMatch(values -> values.size() != 1)) {
            throw invalid();
        }
        String status = params.getFirst("status");
        if (status != null && !"PENDING".equals(status)) {
            throw invalid();
        }
        Direction direction = switch (params.getFirst("direction")) {
            case null -> Direction.BOTH;
            case "INCOMING" -> Direction.INCOMING;
            case "OUTGOING" -> Direction.OUTGOING;
            default -> throw invalid();
        };
        int page = integer(params.getFirst("page"), 0);
        int size = integer(params.getFirst("pageSize"), 20);
        if (size < 1 || size > 100) {
            throw invalid();
        }
        return response(HttpStatus.OK, requests.list(actor, direction, page, size));
    }

    @GetMapping(path = PATH + "/{id}", produces = JSON)
    ResponseEntity<View> get(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String id,
                             @RequestParam MultiValueMap<String, String> params) {
        if (!params.isEmpty()) {
            throw invalid();
        }
        return response(HttpStatus.OK, requests.get(actor, uuid(id)));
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
        } catch (NumberFormatException invalid) {
            throw invalid();
        }
    }

    private static <T> ResponseEntity<T> response(HttpStatus status, T result) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(result);
    }
}
