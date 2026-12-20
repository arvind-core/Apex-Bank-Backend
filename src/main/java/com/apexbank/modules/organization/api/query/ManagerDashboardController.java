package com.apexbank.modules.organization.api.query;

import com.apexbank.modules.organization.application.query.ManagerDashboardViews.Dashboard;
import com.apexbank.modules.organization.application.query.ManagerDashboardViews.FinancialPosition;
import com.apexbank.modules.organization.application.query.ManagerDashboardViews.WorkQueue;
import com.apexbank.modules.organization.application.query.ReadManagerDashboard;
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
class ManagerDashboardController {
    private final ReadManagerDashboard reads;

    @GetMapping("/work-queue")
    ResponseEntity<WorkQueue> workQueue(@AuthenticationPrincipal AuthenticatedIdentity identity, @PathVariable String branchId,
            HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var query = OrganizationRequest.workQueue(input);
        return ok(reads.workQueue(identity, OrganizationRequest.id(branchId), query.type(), query.page()));
    }

    @GetMapping("/financial-position")
    ResponseEntity<FinancialPosition> financialPosition(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @PathVariable String branchId, HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        OrganizationRequest.requireEmpty(input);
        return ok(reads.financialPosition(identity, OrganizationRequest.id(branchId)));
    }

    @GetMapping("/dashboard")
    ResponseEntity<Dashboard> dashboard(@AuthenticationPrincipal AuthenticatedIdentity identity, @PathVariable String branchId,
            HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        OrganizationRequest.requireEmpty(input);
        return ok(reads.dashboard(identity, OrganizationRequest.id(branchId)));
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
