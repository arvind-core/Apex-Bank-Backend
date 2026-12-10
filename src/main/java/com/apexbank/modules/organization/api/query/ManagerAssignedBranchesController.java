package com.apexbank.modules.organization.api.query;

import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.modules.organization.application.query.OrganizationViews.AssignedBranches;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(OrganizationReadHttpEnabled.class)
class ManagerAssignedBranchesController {
    private final ManagerBranchAccess access;

    @GetMapping(path = "/api/v1/manager/branches", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<AssignedBranches> branches(@AuthenticationPrincipal AuthenticatedIdentity identity,
            HttpServletRequest request, @RequestParam MultiValueMap<String, String> input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        OrganizationRequest.requireEmpty(input);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(access.assignedBranches(identity));
    }
}
