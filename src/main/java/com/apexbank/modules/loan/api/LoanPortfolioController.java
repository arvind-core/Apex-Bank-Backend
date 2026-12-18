package com.apexbank.modules.loan.api;

import com.apexbank.modules.loan.application.LoanPortfolio;
import com.apexbank.modules.loan.application.LoanPortfolio.EmiFilters;
import com.apexbank.modules.loan.application.LoanPortfolio.LoanFilters;
import com.apexbank.modules.loan.application.LoanPortfolio.Paging;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.Set;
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

import static com.apexbank.modules.loan.api.LoanHttpRequest.*;

@RestController
@RequestMapping(path = "/api/v1/loans", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(LoanProductsController.CustomerEnabled.class)
@RequiredArgsConstructor
class LoanPortfolioController {
    private final LoanPortfolio portfolio;

    @GetMapping
    ResponseEntity<LoanPortfolio.Page<LoanPortfolio.LoanView>> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                                   @RequestParam MultiValueMap<String, String> params) {
        filters(params, Set.of("loanProductId", "status", "fromDate", "toDate", "page", "pageSize"));
        var product = params.getFirst("loanProductId");
        var query = new LoanFilters(product == null ? null : uuid(product), params.getFirst("status"),
                date(params.getFirst("fromDate"), "0001-01-01"), date(params.getFirst("toDate"), "9999-12-31"), paging(params));
        return response(portfolio.list(actor, query));
    }

    @GetMapping({"/{loanId}", "/{loanId}/summary"})
    ResponseEntity<LoanPortfolio.Details> get(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String loanId) {
        return response(portfolio.get(actor, uuid(loanId)));
    }

    @GetMapping("/{loanId}/emis")
    ResponseEntity<LoanPortfolio.Page<LoanPortfolio.Emi>> emis(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                               @PathVariable String loanId,
                                                               @RequestParam MultiValueMap<String, String> params) {
        filters(params, Set.of("status", "dueFrom", "dueTo", "page", "pageSize"));
        var query = new EmiFilters(params.getFirst("status"), date(params.getFirst("dueFrom"), "0001-01-01"),
                date(params.getFirst("dueTo"), "9999-12-31"), paging(params));
        return response(portfolio.emis(actor, uuid(loanId), query));
    }

    @GetMapping("/{loanId}/emis/{emiId}")
    ResponseEntity<LoanPortfolio.Emi> emi(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String loanId,
                                          @PathVariable String emiId) {
        return response(portfolio.emi(actor, uuid(loanId), uuid(emiId)));
    }

    @GetMapping("/{loanId}/payments")
    ResponseEntity<LoanPortfolio.Page<LoanPortfolio.Payment>> payments(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String loanId, @RequestParam MultiValueMap<String, String> params) {
        filters(params, Set.of("fromDate", "toDate", "page", "pageSize"));
        return response(portfolio.payments(actor, uuid(loanId), date(params.getFirst("fromDate"), "0001-01-01"),
                date(params.getFirst("toDate"), "9999-12-31"), paging(params)));
    }

    @GetMapping("/{loanId}/early-closure-quote")
    ResponseEntity<LoanPortfolio.ClosureQuote> quote(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String loanId) {
        return response(portfolio.quote(actor, uuid(loanId)));
    }

    private static Paging paging(MultiValueMap<String, String> params) {
        return new Paging(pageValue(params.getFirst("page"), 0), pageValue(params.getFirst("pageSize"), 20));
    }

    private static LocalDate date(String value, String fallback) {
        var text = Objects.requireNonNullElse(value, fallback);
        if (!text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || text.startsWith("0000")) {
            throw invalid();
        }
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException malformed) {
            throw invalid();
        }
    }

    private static <T> ResponseEntity<T> response(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }
}
