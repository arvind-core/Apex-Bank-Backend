package com.apexbank.modules.loan.api;

import com.apexbank.modules.loan.application.LoanProducts;
import com.apexbank.modules.loan.domain.LoanProductDetails;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.loan.api.LoanHttpRequest.*;

final class LoanProductsController {
    private static final String RESOURCE = "/loan-products";
    private static final String ITEM = RESOURCE + "/{productId}";
    private static final Set<String> CREATE = Set.of("code", "name", "description", "active", "minimumAmount",
            "maximumAmount", "annualInterestRate", "minimumTenureMonths", "maximumTenureMonths", "processingFeeRate",
            "earlyClosureFeeRate", "minimumAge", "maximumAge", "minimumTrustScore", "overdueFee");
    private static final Set<String> PATCH = Set.of("expectedVersion", "name", "description", "active", "minimumAmount",
            "maximumAmount", "annualInterestRate", "minimumTenureMonths", "maximumTenureMonths", "processingFeeRate",
            "earlyClosureFeeRate", "minimumAge", "maximumAge", "minimumTrustScore", "overdueFee");

    private LoanProductsController() {}

    @RestController
    @RequestMapping(path = "/api/v1", produces = MediaType.APPLICATION_JSON_VALUE)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @Conditional(CustomerEnabled.class)
    @RequiredArgsConstructor
    static class Customer {
        private final LoanProducts products;
        private final JsonMapper json;

        @GetMapping(RESOURCE)
        ResponseEntity<LoanProducts.ProductPage> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                       @RequestParam MultiValueMap<String, String> params) {
            filters(params, Set.of("page", "pageSize"));
            return response(products.customerList(actor, page(params), size(params)));
        }

        @GetMapping(ITEM)
        ResponseEntity<LoanProductDetails> get(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                               @PathVariable String productId) {
            return response(products.customerGet(actor, uuid(productId)));
        }

        @PostMapping(path = ITEM + "/emi-preview", consumes = MediaType.APPLICATION_JSON_VALUE)
        ResponseEntity<LoanProducts.Preview> preview(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                      @PathVariable String productId, HttpServletRequest request,
                                                      InputStream input) {
            var body = read(json, request, input, Set.of("amount", "tenureMonths"));
            return response(products.preview(actor, uuid(productId), decimal(body, "amount", 2),
                    integer(body, "tenureMonths")));
        }
    }

    @RestController
    @RequestMapping(path = "/api/v1/admin", produces = MediaType.APPLICATION_JSON_VALUE)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @Conditional(AdminEnabled.class)
    @RequiredArgsConstructor
    static class Admin {
        private final LoanProducts products;
        private final JsonMapper json;

        @GetMapping(RESOURCE)
        ResponseEntity<LoanProducts.ProductPage> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                       @RequestParam MultiValueMap<String, String> params) {
            filters(params, Set.of("page", "pageSize", "active"));
            Boolean active = switch (params.getFirst("active")) {
                case null -> null;
                case "true" -> true;
                case "false" -> false;
                default -> throw invalid();
            };
            return response(products.adminList(actor, active, page(params), size(params)));
        }

        @GetMapping(ITEM)
        ResponseEntity<LoanProductDetails> get(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                               @PathVariable String productId) {
            return response(products.adminGet(actor, uuid(productId)));
        }

        @PostMapping(path = RESOURCE, consumes = MediaType.APPLICATION_JSON_VALUE)
        ResponseEntity<LoanProductDetails> create(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                  HttpServletRequest request, InputStream input) {
            var body = read(json, request, input, CREATE);
            var created = products.create(actor, text(body, "code"), edit(body), key(request));
            return ResponseEntity.created(URI.create("/api/v1/admin" + RESOURCE + "/" + created.productId()))
                    .cacheControl(CacheControl.noStore()).body(created);
        }

        @PatchMapping(path = ITEM, consumes = MediaType.APPLICATION_JSON_VALUE)
        ResponseEntity<LoanProductDetails> update(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                  @PathVariable String productId, HttpServletRequest request,
                                                  InputStream input) {
            var body = read(json, request, input, PATCH);
            if (body.size() < 2) {
                throw invalid();
            }
            return response(products.update(actor, uuid(productId), longValue(body, "expectedVersion"),
                    edit(body), key(request)));
        }
    }

    private static LoanProducts.Edit edit(JsonNode body) {
        return new LoanProducts.Edit(body.has("name") ? text(body, "name") : null,
                body.has("description") ? text(body, "description") : null, optionalFlag(body, "active"),
                optionalDecimal(body, "minimumAmount", 2), optionalDecimal(body, "maximumAmount", 2),
                optionalDecimal(body, "annualInterestRate", 4), optionalInteger(body, "minimumTenureMonths"),
                optionalInteger(body, "maximumTenureMonths"), optionalDecimal(body, "processingFeeRate", 4),
                optionalDecimal(body, "earlyClosureFeeRate", 4), optionalInteger(body, "minimumAge"),
                optionalInteger(body, "maximumAge"), optionalInteger(body, "minimumTrustScore"),
                optionalDecimal(body, "overdueFee", 2));
    }

    private static BigDecimal optionalDecimal(JsonNode body, String field, int scale) {
        return body.has(field) ? decimal(body, field, scale) : null;
    }

    private static Integer optionalInteger(JsonNode body, String field) {
        return body.has(field) ? integer(body, field) : null;
    }

    private static int page(MultiValueMap<String, String> params) {
        return pageValue(params.getFirst("page"), 0);
    }

    private static int size(MultiValueMap<String, String> params) {
        return pageValue(params.getFirst("pageSize"), 20);
    }

    private static <T> ResponseEntity<T> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    static class CustomerEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.customerAccounts(context.getEnvironment());
        }
    }

    static class AdminEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.organization(context.getEnvironment());
        }
    }
}
