package com.apexbank.modules.organization.api.query;

import com.apexbank.modules.organization.application.branch.UpdateBranchDetails;
import com.apexbank.modules.organization.application.query.OrganizationViews.BranchAssignment;
import com.apexbank.modules.organization.application.query.OrganizationViews.BranchView;
import com.apexbank.modules.organization.application.query.OrganizationViews.CurrentManager;
import com.apexbank.modules.organization.application.query.OrganizationViews.ManagerAssignment;
import com.apexbank.modules.organization.application.query.OrganizationViews.ManagerView;
import com.apexbank.modules.organization.application.query.OrganizationViews.Page;
import com.apexbank.modules.organization.application.query.ReadOrganization;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequiredArgsConstructor
@RequestMapping(path = "/api/v1/admin", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(OrganizationReadHttpEnabled.class)
class AdminOrganizationQueryController {
    private final ReadOrganization reads;
    private final UpdateBranchDetails updates;
    private final JsonMapper json;

    @GetMapping("/branches")
    ResponseEntity<Page<BranchView>> branches(@AuthenticationPrincipal AuthenticatedIdentity admin,
            HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return reply(reads.branches(admin, OrganizationRequest.branches(input)));
    }

    @GetMapping("/branches/{branchId}")
    ResponseEntity<BranchView> branch(@AuthenticationPrincipal AuthenticatedIdentity admin,
            @PathVariable String branchId, HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        validateSingle(request, input);
        return reply(reads.branch(admin, OrganizationRequest.id(branchId)));
    }

    @PatchMapping(path = "/branches/{branchId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<BranchView> patch(@AuthenticationPrincipal AuthenticatedIdentity admin,
            @PathVariable String branchId, HttpServletRequest request, InputStream input,
            @RequestParam MultiValueMap<String, String> query) {
        validateSingle(request, query);
        var patch = BranchDetailsPatch.read(json, input);
        return reply(updates.update(admin, OrganizationRequest.id(branchId), patch.name(), patch.address()));
    }

    @GetMapping("/branches/{branchId}/manager")
    ResponseEntity<CurrentManager> currentManager(@AuthenticationPrincipal AuthenticatedIdentity admin,
            @PathVariable String branchId, HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        validateSingle(request, input);
        return reply(reads.currentManager(admin, OrganizationRequest.id(branchId)));
    }

    @GetMapping("/branches/{branchId}/manager-assignments")
    ResponseEntity<Page<BranchAssignment>> branchAssignments(@AuthenticationPrincipal AuthenticatedIdentity admin,
            @PathVariable String branchId, HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return reply(reads.branchAssignments(admin, OrganizationRequest.id(branchId), OrganizationRequest.assignments(input)));
    }

    @GetMapping("/managers")
    ResponseEntity<Page<ManagerView>> managers(@AuthenticationPrincipal AuthenticatedIdentity admin,
            HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return reply(reads.managers(admin, OrganizationRequest.managers(input)));
    }

    @GetMapping("/managers/{managerId}")
    ResponseEntity<ManagerView> manager(@AuthenticationPrincipal AuthenticatedIdentity admin,
            @PathVariable String managerId, HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        validateSingle(request, input);
        return reply(reads.manager(admin, OrganizationRequest.id(managerId)));
    }

    @GetMapping("/managers/{managerId}/branches")
    ResponseEntity<Page<ManagerAssignment>> managerAssignments(@AuthenticationPrincipal AuthenticatedIdentity admin,
            @PathVariable String managerId, HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return reply(reads.managerAssignments(admin, OrganizationRequest.id(managerId), OrganizationRequest.assignments(input)));
    }

    private static void validateSingle(HttpServletRequest request, MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        OrganizationRequest.requireEmpty(input);
    }

    private static <T> ResponseEntity<T> reply(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}
